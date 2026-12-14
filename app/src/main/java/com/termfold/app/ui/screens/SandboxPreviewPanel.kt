package com.termfold.app.ui.screens

import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termfold.app.R
import com.termfold.app.sandbox.SandboxController
import com.termfold.app.sandbox.SandboxRuntime
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The Sandbox Preview tab in a project's Files & Sessions panel.
 *
 * It shares [SandboxRuntime] with Settings and with `shellforge-sandbox`, so a CLI launch shows up
 * here immediately. Frames come from the slot's native display through the Binder control channel;
 * until a guest display is attached the panel says so instead of drawing a fake app. The buttons
 * still exercise the real input path, which is how the native runtime is verified.
 */
@Composable
fun SandboxPreviewPanel(
    folderName: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val store by SandboxRuntime.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    var text by remember { mutableStateOf("") }
    var logs by remember { mutableStateOf<List<String>>(emptyList()) }

    val apk = store.apk
    val running = store.slots.values.firstOrNull()
    val lowRamMessage = stringResource(
        R.string.sandbox_preview_low_ram,
        Formatter.formatShortFileSize(context, store.totalRamBytes),
    )

    fun refreshLogs() {
        scope.launch {
            val pkg = store.apk?.packageName.orEmpty()
            logs = withContext(Dispatchers.IO) { SandboxRuntime.logs(context, pkg, 12) }
        }
    }

    LaunchedEffect(store.revision) {
        val pkg = store.apk?.packageName.orEmpty()
        logs = withContext(Dispatchers.IO) { SandboxRuntime.logs(context, pkg, 12) }
    }

    // Live frames: one every 1.2 s while a slot is running. The call blocks on the slot's reply,
    // so it stays on IO; a missing native display returns null and the placeholder stays up.
    LaunchedEffect(running?.slot, store.revision) {
        val pkg = running?.packageName ?: run {
            frame = null
            return@LaunchedEffect
        }
        while (true) {
            val bytes = withContext(Dispatchers.IO) {
                SandboxRuntime.screenshot(context, pkg).getOrNull()
            }
            if (bytes != null) {
                frame = runCatching {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            } else {
                frame = null
            }
            delay(1_200)
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        error = null
        scope.launch {
            withContext(Dispatchers.IO) { SandboxRuntime.install(context, uri) }
                .onSuccess { error = null }
                .onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = false
        }
    }

    fun launch(slot: String) {
        val selected = apk ?: return
        if (store.lowRam) {
            error = lowRamMessage
            return
        }
        SandboxRuntime.run(context, selected.packageName, slot)
            .onSuccess { error = null }
            .onFailure { error = it.message ?: it.javaClass.simpleName }
    }

    fun stop() {
        SandboxRuntime.stopAll(context)
        frame = null
    }

    fun input(action: String, args: JSONObject = JSONObject()) {
        val pkg = running?.packageName ?: apk?.packageName ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                SandboxRuntime.input(context, pkg, action, args.toString())
            }.onFailure { error = it.message ?: it.javaClass.simpleName }
                .onSuccess { error = null }
        }
    }

    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.sandbox_preview_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
                Text(
                    folderName,
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BareIconButton(
                icon = TermFoldIcons.Close,
                contentDescription = stringResource(R.string.action_close),
                onClick = onClose,
                tint = Palette.TextDim,
                size = 36,
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 12.dp,
                end = 12.dp,
                bottom = 20.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                SandboxMiniCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                apk?.label ?: stringResource(R.string.sandbox_no_apk),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (apk == null) Palette.TextFaint else Palette.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                apk?.subtitle ?: stringResource(R.string.sandbox_no_apk_hint),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = Palette.TextFaint,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        MiniButton(
                            label = stringResource(R.string.sandbox_preview_install),
                            enabled = store.slots.isEmpty() && !busy,
                        ) {
                            picker.launch(arrayOf("application/vnd.android.package-archive"))
                        }
                    }
                    error?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, style = MaterialTheme.typography.labelSmall, color = Palette.Pink)
                    }
                }
            }

            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.Bg),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        frame != null -> Image(
                            bitmap = frame!!,
                            contentDescription = stringResource(R.string.sandbox_preview_frame),
                            modifier = Modifier.fillMaxSize(),
                        )
                        running != null -> Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(12.dp),
                        ) {
                            Text(
                                stringResource(
                                    R.string.sandbox_preview_display_unavailable,
                                    SandboxController.slotLabel(running!!.slot),
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.Yellow,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                running!!.hooks,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = Mono,
                                    fontSize = 9.sp,
                                ),
                                color = Palette.TextFaint,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        else -> Text(
                            stringResource(R.string.sandbox_preview_idle),
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextFaint,
                        )
                    }
                }
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (running != null) {
                        MiniButton(
                            label = stringResource(R.string.sandbox_preview_stop),
                            accent = Palette.Pink,
                            enabled = true,
                            modifier = Modifier.weight(1f),
                        ) { stop() }
                    } else {
                        MiniButton(
                            label = stringResource(R.string.sandbox_preview_launch_p0),
                            enabled = apk != null,
                            modifier = Modifier.weight(1f),
                        ) { launch(SandboxController.SLOT_P0) }
                        MiniButton(
                            label = stringResource(R.string.sandbox_preview_launch_p1),
                            enabled = apk != null && SandboxController.SLOT_P0 in store.slots,
                            modifier = Modifier.weight(1f),
                        ) { launch(SandboxController.SLOT_P1) }
                    }
                }
            }

            item {
                SandboxMiniCard {
                    Text(
                        stringResource(R.string.sandbox_preview_memory, Formatter.formatShortFileSize(context, store.totalRamBytes)),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                        color = if (store.lowRam) Palette.Pink else Palette.Green,
                    )
                }
            }

            item {
                SandboxMiniCard {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        InputKey("←") { input("keyevent", JSONObject().put("keyevent", "KEYCODE_DPAD_LEFT")) }
                        InputKey("↑") { input("keyevent", JSONObject().put("keyevent", "KEYCODE_DPAD_UP")) }
                        InputKey("↓") { input("keyevent", JSONObject().put("keyevent", "KEYCODE_DPAD_DOWN")) }
                        InputKey("→") { input("keyevent", JSONObject().put("keyevent", "KEYCODE_DPAD_RIGHT")) }
                        Spacer(Modifier.weight(1f))
                        InputKey(stringResource(R.string.sandbox_preview_back)) { input("back") }
                        InputKey(stringResource(R.string.sandbox_preview_home)) { input("home") }
                        InputKey("↵") { input("enter") }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = Palette.Text,
                                fontSize = 12.sp,
                                fontFamily = Mono,
                            ),
                            cursorBrush = SolidColor(Palette.Accent),
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Palette.Field)
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            decorationBox = { inner ->
                                if (text.isEmpty()) {
                                    Text(
                                        stringResource(R.string.sandbox_preview_text_hint),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Palette.TextFaint,
                                    )
                                }
                                inner()
                            },
                        )
                        Spacer(Modifier.width(6.dp))
                        MiniButton(
                            label = stringResource(R.string.sandbox_preview_send),
                            enabled = text.isNotBlank() && running != null,
                        ) {
                            input("text", JSONObject().put("text", text))
                            text = ""
                        }
                    }
                }
            }

            item {
                SandboxMiniCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.sandbox_preview_logs),
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextDim,
                            modifier = Modifier.weight(1f),
                        )
                        MiniButton(
                            label = stringResource(R.string.sandbox_logs_refresh),
                            enabled = true,
                        ) {
                            refreshLogs()
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    if (logs.isEmpty()) {
                        Text(
                            stringResource(R.string.sandbox_logs_empty),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                            color = Palette.TextFaint,
                        )
                    } else {
                        logs.takeLast(8).forEach { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = Mono,
                                    fontSize = 9.sp,
                                ),
                                color = Palette.TextFaint,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            item {
                Text(
                    stringResource(R.string.sandbox_preview_attribution),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    color = Palette.TextFaint,
                )
            }
        }
    }
}

@Composable
private fun SandboxMiniCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.Card)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        content = content,
    )
}

@Composable
private fun MiniButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    accent: Color = Palette.Accent,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .height(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) accent.copy(alpha = 0.16f) else Palette.Field)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = if (enabled) accent else Palette.TextFaint,
            maxLines = 1,
        )
    }
}

@Composable
private fun InputKey(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Palette.Field)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Palette.Text)
    }
}

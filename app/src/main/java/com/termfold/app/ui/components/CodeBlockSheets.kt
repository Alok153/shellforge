package com.termfold.app.ui.components

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.termfold.app.shell.Projects
import com.termfold.app.ui.screens.WorkbenchRequest
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Fenced code block with the compact single-row action bar: Live Preview (for HTML/SVG/Markdown),
 * Use in Project (Workbench), SAF Download and Copy with checkmark feedback. The action bar lives
 * outside the horizontally scrolling code text, so swiping code never clips or hides the header.
 */
@Composable
internal fun CodeBlockWithActions(language: String, code: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val annotated = remember(language, code) { highlightCode(language, code) }
    val mime = remember(language) { CodeBlockActions.mimeType(language) }
    val suggested = remember(language) { CodeBlockActions.suggestedFilename(language) }
    val previewable = remember(language) { CodeBlockActions.isPreviewable(language) }
    var copied by remember { mutableStateOf(false) }
    var saveMessage by remember { mutableStateOf<String?>(null) }
    var showPreview by remember { mutableStateOf(false) }
    var showProjectSheet by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }
    LaunchedEffect(saveMessage) {
        if (saveMessage != null) {
            delay(2400)
            saveMessage = null
        }
    }

    val createDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(if (mime.startsWith("text/") || mime.startsWith("application/")) mime else "text/plain"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val stream = context.contentResolver.openOutputStream(uri, "wt")
                            ?: error("No output stream")
                        stream.use { it.write(code.toByteArray(Charsets.UTF_8)) }
                    }.isSuccess
                }
                saveMessage = if (ok) "Downloaded" else "Save failed"
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.Card)
            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(10.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 2.dp, top = 2.dp, bottom = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = language.ifBlank { "code" },
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 11.sp),
                color = Palette.TextFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            saveMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = if (message == "Downloaded") Palette.Green else Palette.Pink,
                    maxLines = 1,
                )
                Spacer(Modifier.width(4.dp))
            }
            if (previewable) {
                CodeActionButton(
                    icon = TermFoldIcons.Eye,
                    description = "Live preview",
                    tint = Palette.Blue,
                    onClick = { showPreview = true },
                )
            }
            CodeActionButton(
                icon = TermFoldIcons.Folder,
                description = "Use in project",
                tint = Palette.TextDim,
                onClick = { showProjectSheet = true },
            )
            CodeActionButton(
                icon = TermFoldIcons.Download,
                description = "Download code",
                tint = Palette.TextDim,
                onClick = { runCatching { createDocument.launch(suggested) } },
            )
            CodeActionButton(
                icon = if (copied) TermFoldIcons.Check else TermFoldIcons.Copy,
                description = if (copied) "Copied" else "Copy code",
                tint = if (copied) Palette.Green else Palette.TextFaint,
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(android.content.ClipData.newPlainText("code", code).toClipEntry())
                        copied = true
                    }
                },
            )
        }
        Text(
            text = annotated,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 12.5.sp, lineHeight = 18.sp),
            color = Palette.TermOut,
            softWrap = false,
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        )
    }

    if (showPreview) {
        CodePreviewDialog(
            language = language,
            code = code,
            onDismiss = { showPreview = false },
        )
    }
    if (showProjectSheet) {
        UseInProjectSheet(
            language = language,
            code = code,
            onDismiss = { showProjectSheet = false },
        )
    }
}

@Composable
private fun CodeActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
    tint: Color = Palette.TextFaint,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
    }
}

private class PreviewBridge(private val onError: (String) -> Unit) {
    @JavascriptInterface
    fun reportError(message: String) {
        onError(message)
    }
}

/**
 * Full-screen sandboxed Live Preview: JS runs, file/content access is disabled, navigation away
 * from the generated document is blocked, and uncaught page errors surface as a JS error pill.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CodePreviewDialog(language: String, code: String, onDismiss: () -> Unit) {
    var desktop by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableStateOf(0) }
    var lastError by remember { mutableStateOf<String?>(null) }
    var showErrorDetail by remember { mutableStateOf(false) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val bridge = remember {
        PreviewBridge { message ->
            mainHandler.post {
                if (lastError == null || lastError != message) lastError = message
            }
        }
    }
    val document = remember(language, code, desktop) {
        CodeBlockActions.previewDocument(language, code, desktop)
    }
    LaunchedEffect(desktop, reloadKey) {
        lastError = null
        showErrorDetail = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Palette.Bg)
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    TermFoldIcons.Eye,
                    contentDescription = null,
                    tint = Palette.Blue,
                    modifier = Modifier.size(17.dp),
                )
                Spacer(Modifier.width(7.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Live Preview",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${CodeBlockActions.canonical(language)} · sandboxed · file access off",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = Palette.TextFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (lastError != null) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Palette.Pink.copy(alpha = 0.16f))
                            .border(1.dp, Palette.Pink.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                            .clickable { showErrorDetail = !showErrorDetail }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            TermFoldIcons.Info,
                            contentDescription = null,
                            tint = Palette.Pink,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "JS error",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                            color = Palette.Pink,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                }
                BareIconButton(TermFoldIcons.Close, "Close preview", onDismiss, size = 34, tint = Palette.TextDim)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PillAction(
                    text = "Mobile",
                    icon = TermFoldIcons.DevicePhone,
                    primary = !desktop,
                    onClick = { desktop = false },
                )
                PillAction(
                    text = "Desktop",
                    icon = TermFoldIcons.DeviceDesktop,
                    primary = desktop,
                    onClick = { desktop = true },
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (desktop) "1280 px" else "390 px",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextFaint,
                )
                BareIconButton(
                    icon = TermFoldIcons.Refresh,
                    contentDescription = "Reload preview",
                    onClick = { reloadKey++ },
                    size = 32,
                    tint = Palette.TextDim,
                )
            }
            if (lastError != null && showErrorDetail) {
                Text(
                    text = lastError.orEmpty(),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.Pink,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Palette.Pink.copy(alpha = 0.10f))
                        .padding(8.dp),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF08080A)),
            ) {
                key(desktop, reloadKey, document) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        onRelease = { view ->
                            runCatching { view.stopLoading() }
                            runCatching { view.removeJavascriptInterface("AndroidPreview") }
                            runCatching { view.destroy() }
                        },
                        factory = { ctx ->
                            WebView(ctx).apply {
                                setBackgroundColor(android.graphics.Color.parseColor("#08080A"))
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = false
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                settings.setSupportMultipleWindows(false)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                settings.loadWithOverviewMode = desktop
                                settings.useWideViewPort = desktop
                                settings.mediaPlaybackRequiresUserGesture = true
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                val baseUa = settings.userAgentString ?: "Mozilla/5.0"
                                settings.userAgentString = if (desktop) baseUa.replace("Mobile", "Desktop") else baseUa
                                addJavascriptInterface(bridge, "AndroidPreview")
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                        val scheme = request.url.scheme?.lowercase()
                                        return !(scheme == "about" || scheme == "data" || scheme == "blob")
                                    }

                                    override fun onReceivedError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        error: WebResourceError,
                                    ) {
                                        if (request.isForMainFrame) {
                                            val desc = error.description?.toString().orEmpty()
                                            mainHandler.post {
                                                lastError = "Page error${if (desc.isBlank()) "" else ": $desc"}"
                                            }
                                        }
                                    }
                                }
                                loadDataWithBaseURL(null, document, "text/html", "utf-8", null)
                            }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UseInProjectSheet(language: String, code: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val projectsRoot = remember { Projects.dir(context) }
    val suggested = remember(language) { CodeBlockActions.suggestedFilename(language) }
    var projects by remember { mutableStateOf<List<File>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var useNew by remember { mutableStateOf(false) }
    var selectedPath by remember { mutableStateOf<String?>(null) }
    var filename by remember(language) { mutableStateOf(suggested) }
    var newProjectName by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var overwriteTarget by remember { mutableStateOf<Pair<File, File>?>(null) }
    var saved by remember { mutableStateOf<Pair<File, File>?>(null) }

    LaunchedEffect(Unit) {
        val list = withContext(Dispatchers.IO) {
            projectsRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        }
        projects = list
        selectedPath = list.firstOrNull()?.absolutePath
        useNew = list.isEmpty()
        loaded = true
    }

    fun computeTarget(): Pair<File, File>? {
        val safeName = CodeBlockActions.safeFilename(filename, language)
        if (safeName == null) {
            error = "Enter a filename without slashes, quotes or .."
            return null
        }
        val projectDir: File = if (useNew) {
            val cleaned = newProjectName.trim()
            if (
                cleaned.isBlank() ||
                cleaned == "." || cleaned == ".." ||
                cleaned.startsWith(".") ||
                cleaned.contains("..") ||
                cleaned.any { it == '/' || it == '\\' || it == '\u0000' } ||
                cleaned.length > 80
            ) {
                error = "Enter a valid project name (no slashes, leading dots or ..)."
                return null
            }
            File(projectsRoot, cleaned)
        } else {
            val dir = projects.firstOrNull { it.absolutePath == selectedPath }
            if (dir == null) {
                error = "Pick an existing project or create a new one."
                return null
            }
            dir
        }
        val file = File(projectDir, safeName)
        if (!CodeBlockActions.isInsideProject(projectDir, file)) {
            error = "That file path leaves the project folder."
            return null
        }
        return projectDir to file
    }

    fun writeFile(projectDir: File, file: File) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    projectDir.mkdirs()
                    file.writeText(code, Charsets.UTF_8)
                }.isSuccess
            }
            if (ok) {
                error = null
                overwriteTarget = null
                saved = projectDir to file
            } else {
                error = "Could not save ${file.name}. Check storage permissions."
            }
        }
    }

    fun save() {
        error = null
        val (projectDir, file) = computeTarget() ?: return
        if (file.exists()) {
            overwriteTarget = projectDir to file
        } else {
            writeFile(projectDir, file)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    TermFoldIcons.Folder,
                    contentDescription = null,
                    tint = Palette.Accent,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Use in Project",
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                    modifier = Modifier.weight(1f),
                )
                BareIconButton(TermFoldIcons.Close, "Close", onDismiss, size = 32, tint = Palette.TextDim)
            }
            val savedPair = saved
            if (savedPair != null) {
                val (projectDir, file) = savedPair
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Palette.Card)
                        .border(1.dp, Palette.BorderSoft, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        TermFoldIcons.CheckCircle,
                        contentDescription = null,
                        tint = Palette.Green,
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Saved to project",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = "${projectDir.name}/${file.name}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 11.5.sp),
                        color = Palette.TextDim,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PillAction(text = "Done", onClick = onDismiss)
                    Spacer(Modifier.width(8.dp))
                    PrimaryButton(
                        icon = TermFoldIcons.OpenExternal,
                        label = "Open in Workbench",
                        onClick = {
                            WorkbenchRequest.request(projectDir.absolutePath, file.absolutePath)
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PillAction(
                        text = "Existing project",
                        icon = TermFoldIcons.Folder,
                        primary = !useNew,
                        onClick = {
                            useNew = false
                            error = null
                        },
                    )
                    PillAction(
                        text = "New project",
                        icon = TermFoldIcons.FolderPlus,
                        primary = useNew,
                        onClick = {
                            useNew = true
                            error = null
                        },
                    )
                }
                Spacer(Modifier.height(10.dp))
                if (useNew) {
                    LabeledInput(
                        label = "Project name",
                        value = newProjectName,
                        onValueChange = {
                            newProjectName = it
                            error = null
                        },
                        placeholder = "my-web-app",
                    )
                    Spacer(Modifier.height(8.dp))
                } else {
                    Text(
                        text = "Workbench project",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(4.dp))
                    if (!loaded) {
                        Text(
                            text = "Loading projects…",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextFaint,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else if (projects.isEmpty()) {
                        Text(
                            text = "No projects yet — switch to New project to create one.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextFaint,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 210.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, Palette.BorderSoft, RoundedCornerShape(12.dp)),
                        ) {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                projects.forEach { dir ->
                                    val selected = dir.absolutePath == selectedPath
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(if (selected) Palette.AccentSoft else Color.Transparent)
                                            .clickable {
                                                selectedPath = dir.absolutePath
                                                error = null
                                            }
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            TermFoldIcons.Folder,
                                            contentDescription = null,
                                            tint = if (selected) Palette.Accent else Palette.TextDim,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = dir.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Palette.Text,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (selected) {
                                            Icon(
                                                TermFoldIcons.Check,
                                                contentDescription = "Selected",
                                                tint = Palette.Accent,
                                                modifier = Modifier.size(15.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                LabeledInput(
                    label = "File name",
                    value = filename,
                    onValueChange = {
                        filename = it
                        error = null
                    },
                    placeholder = suggested,
                )
                val projectNamePreview = if (useNew) {
                    newProjectName.trim().ifBlank { "<project>" }
                } else {
                    projects.firstOrNull { it.absolutePath == selectedPath }?.name ?: "<project>"
                }
                val safeNamePreview = CodeBlockActions.safeFilename(filename, language) ?: filename.trim()
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Target: ~/projects/$projectNamePreview/$safeNamePreview",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.5.sp),
                    color = Palette.TextFaint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                error?.let { message ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Pink,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PillAction(text = "Cancel", onClick = onDismiss)
                    Spacer(Modifier.width(8.dp))
                    PrimaryButton(
                        icon = TermFoldIcons.Save,
                        label = if (useNew) "Save to New Project" else "Save to Project",
                        onClick = { save() },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    overwriteTarget?.let { (projectDir, file) ->
        AlertDialog(
            onDismissRequest = { overwriteTarget = null },
            containerColor = Palette.CardElevated,
            title = {
                Text("Overwrite file?", color = Palette.Text, style = MaterialTheme.typography.titleMedium)
            },
            text = {
                Text(
                    "${projectDir.name}/${file.name} already exists. Replace its contents with this code block?",
                    color = Palette.TextDim,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = { writeFile(projectDir, file) }) {
                    Text("Overwrite", color = Palette.Pink, style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = {
                TextButton(onClick = { overwriteTarget = null }) {
                    Text("Cancel", color = Palette.TextDim, style = MaterialTheme.typography.labelLarge)
                }
            },
        )
    }
}

package com.termfold.app.ui.screens

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.SessionKind
import com.termfold.app.llm.BackendPreference
import com.termfold.app.llm.EngineKind
import com.termfold.app.llm.EngineStatus
import com.termfold.app.llm.HuggingFaceCatalog
import com.termfold.app.llm.LoadConfig
import com.termfold.app.llm.LocalEngineBackend
import com.termfold.app.llm.LocalLlmClient
import com.termfold.app.llm.LocalModelCatalogEntry
import com.termfold.app.llm.LocalModelEntry
import com.termfold.app.llm.LocalModelStore
import com.termfold.app.llm.LocalModelVariant
import com.termfold.app.llm.LocalModelsCatalog
import com.termfold.app.llm.LocalWiring
import com.termfold.app.llm.PreflightGuard
import com.termfold.app.llm.PreflightRequest
import com.termfold.app.llm.ServerConfig
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class LocalModelsSnapshot(
    val entries: List<LocalModelEntry>,
    val status: EngineStatus,
    val server: ServerConfig,
    val wiringEnabled: Boolean,
    val availableRamBytes: Long,
    val availableStorageBytes: Long,
    val totalRamBytes: Long = 0L,
)

private suspend fun readSnapshot(context: Context): LocalModelsSnapshot {
    val app = context.applicationContext
    return withContext(Dispatchers.IO) {
        LocalModelsSnapshot(
            entries = LocalModelStore(app).list(),
            status = LocalModelStore.readStatus(app),
            server = LocalModelStore.readServerConfig(app),
            wiringEnabled = LocalModelStore.isWiringEnabled(app),
            availableRamBytes = PreflightGuard.availableRamBytes(app),
            availableStorageBytes = PreflightGuard.availableStorageBytes(
                app,
                LocalModelStore.modelsDir(app),
            ),
            totalRamBytes = PreflightGuard.totalRamBytes(app),
        )
    }
}

/**
 * 1-Tap "Use Local Model": wires OpenCode, Pi, Free-Pi and Repair Agent to the loaded local model
 * and the loopback OpenAI server, and adds the matching default-session presets.
 */
@Composable
internal fun LocalModelWiringCard(
    defaults: List<DefaultSession>,
    onAddDefaultSession: (String, String, SessionKind, String) -> Unit,
    onDeleteDefaultSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenLocalModels: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(EngineStatus()) }
    var server by remember { mutableStateOf(ServerConfig()) }
    var entries by remember { mutableStateOf<List<LocalModelEntry>>(emptyList()) }
    var enabled by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        while (isActive) {
            val snapshot = withContext(Dispatchers.IO) {
                LocalModelsSnapshot(
                    entries = LocalModelStore(app).list(),
                    status = LocalModelStore.readStatus(app),
                    server = LocalModelStore.readServerConfig(app),
                    wiringEnabled = LocalModelStore.isWiringEnabled(app),
                    availableRamBytes = 0L,
                    availableStorageBytes = 0L,
                )
            }
            status = snapshot.status
            server = snapshot.server
            entries = snapshot.entries
            enabled = snapshot.wiringEnabled
            delay(1200)
        }
    }

    fun setWiring(enable: Boolean) {
        if (busy) return
        if (enable && !status.isLoaded) {
            notice = context.getString(R.string.local_models_use_need_loaded)
            return
        }
        busy = true
        scope.launch {
            try {
                if (enable) {
                    val current = withContext(Dispatchers.IO) {
                        val store = LocalModelStore(app)
                        val entriesNow = store.list()
                        val statusNow = LocalModelStore.readStatus(app)
                        val serverNow = LocalModelStore.readServerConfig(app)
                        LocalWiring.enable(app, entriesNow, statusNow, serverNow)
                        Triple(entriesNow, statusNow, serverNow)
                    }
                    val modelId = LocalWiring.selectedModelId(current.second, current.first)
                    val existing = defaults.map { it.name }.toMutableSet()
                    LocalWiring.presets(modelId).forEach { preset ->
                        if (preset.name !in existing) {
                            onAddDefaultSession(preset.name, preset.command, preset.kind, preset.installCommand)
                            existing += preset.name
                        }
                    }
                    enabled = true
                    notice = context.getString(R.string.local_models_wiring_on, current.third.baseUrl)
                } else {
                    withContext(Dispatchers.IO) { LocalWiring.disable(app) }
                    val presetNames = LocalWiring.presets("local-model").map { it.name }.toSet()
                    defaults.filter { it.name in presetNames }.forEach { onDeleteDefaultSession(it.id) }
                    enabled = false
                    notice = context.getString(R.string.local_models_wiring_off)
                }
            } catch (t: Throwable) {
                notice = t.message ?: t.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(if (enabled) Palette.AccentSoft else Palette.Card)
            .border(
                width = 1.dp,
                color = if (enabled) Palette.Accent.copy(alpha = 0.55f) else Color.Transparent,
                shape = RoundedCornerShape(18.dp),
            )
            .padding(horizontal = 15.dp, vertical = 13.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TermFoldIcons.Sparkle, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(
                        if (enabled) R.string.local_models_use_on_title else R.string.local_models_use_title,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.local_models_use_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (enabled) Palette.Field else Palette.Accent)
                    .clickable(enabled = !busy, onClick = { setWiring(!enabled) })
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = if (enabled) Palette.TextDim else Palette.OnAccent,
                    )
                } else {
                    Text(
                        text = stringResource(
                            if (enabled) R.string.local_models_use_turn_off else R.string.local_models_use_title,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (enabled) Palette.Text else Palette.OnAccent,
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (status.isLoaded) {
                "${status.modelName ?: status.modelId} · ${status.engine ?: "local"} · " +
                    "${status.rssMb.toLong().coerceAtLeast(0L)} MB"
            } else if (status.phase == "loading") {
                stringResource(R.string.local_models_phase_loading)
            } else {
                stringResource(R.string.local_models_no_model_loaded)
            },
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
            color = if (status.isLoaded) Palette.Green else Palette.TextFaint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (enabled) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${stringResource(R.string.local_models_wired_line)} · ${server.baseUrl}",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = Palette.Accent,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        notice?.let {
            Spacer(Modifier.height(6.dp))
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextDim,
            )
        }
        if (onOpenLocalModels != null && !enabled) {
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(Palette.Field)
                    .clickable(onClick = onOpenLocalModels)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            ) {
                Text(
                    text = stringResource(R.string.local_models_open),
                    style = MaterialTheme.typography.labelMedium,
                    color = Palette.Accent,
                )
            }
        }
    }
}

/** Settings > Local Models: isolated offline coding engines, downloads, SAF import and server. */
@Composable
fun LocalModelsScreen(
    defaults: List<DefaultSession>,
    onAddDefaultSession: (String, String, SessionKind, String) -> Unit,
    onDeleteDefaultSession: (String) -> Unit,
    uiState: SettingsUiState,
    onBack: () -> Unit,
    wide: Boolean = false,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val store = remember { LocalModelStore(app) }

    var entries by remember { mutableStateOf<List<LocalModelEntry>>(emptyList()) }
    var status by remember { mutableStateOf(EngineStatus()) }
    var serverConfig by remember { mutableStateOf(ServerConfig()) }
    var wiringEnabled by remember { mutableStateOf(false) }
    var availableRamBytes by remember { mutableStateOf(0L) }
    var availableStorageBytes by remember { mutableStateOf(0L) }
    var totalRamBytes by remember { mutableStateOf(0L) }
    var filter by rememberSaveable { mutableStateOf("all") }
    var message by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val downloadProgress = remember { mutableStateMapOf<String, Float>() }
    val downloadErrors = remember { mutableStateMapOf<String, String>() }
    var importBusy by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf<Float?>(null) }
    var pendingDelete by remember { mutableStateOf<LocalModelEntry?>(null) }
    var showServerSettings by rememberSaveable { mutableStateOf(false) }
    var portText by rememberSaveable { mutableStateOf("11435") }
    var tokenText by rememberSaveable { mutableStateOf("") }
    var serverMessage by remember { mutableStateOf<String?>(null) }
    var serverError by remember { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var liveModels by remember { mutableStateOf<List<LocalModelCatalogEntry>>(emptyList()) }
    var liveLoading by remember { mutableStateOf(false) }
    var liveProgress by remember { mutableStateOf(0f) }
    var liveError by remember { mutableStateOf<String?>(null) }
    var liveUpdatedAt by remember { mutableStateOf(0L) }
    var liveFromCache by remember { mutableStateOf(false) }

    fun refreshLiveModels() {
        if (liveLoading) return
        liveLoading = true
        liveProgress = 0f
        liveError = null
        scope.launch {
            try {
                val result = HuggingFaceCatalog.sync(app) { progress ->
                    scope.launch { liveProgress = progress.coerceIn(0f, 1f) }
                }
                liveModels = result
                liveUpdatedAt = System.currentTimeMillis()
                liveFromCache = false
            } catch (t: Throwable) {
                liveError = t.message ?: t.javaClass.simpleName
            } finally {
                liveLoading = false
            }
        }
    }

    fun applySnapshot(snapshot: LocalModelsSnapshot) {
        entries = snapshot.entries
        status = snapshot.status
        serverConfig = snapshot.server
        wiringEnabled = snapshot.wiringEnabled
        availableRamBytes = snapshot.availableRamBytes
        availableStorageBytes = snapshot.availableStorageBytes
        totalRamBytes = snapshot.totalRamBytes
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            runCatching { applySnapshot(readSnapshot(context)) }
            delay(1000)
        }
    }
    LaunchedEffect(Unit) {
        val cached = withContext(Dispatchers.IO) {
            HuggingFaceCatalog.loadCache(HuggingFaceCatalog.cacheFile(app))
        }
        if (liveModels.isEmpty() && cached.entries.isNotEmpty()) {
            liveModels = cached.entries
            liveUpdatedAt = cached.updatedAt
            liveFromCache = true
        }
        if (cached.entries.isEmpty()) refreshLiveModels()
    }
    LaunchedEffect(status.isLoaded) {
        if (status.isLoaded) {
            runCatching { com.termfold.app.llm.LocalLlmMonitor.cancelRecovery(app) }
        }
    }
    LaunchedEffect(showServerSettings) {
        if (showServerSettings) {
            portText = serverConfig.port.toString()
            tokenText = serverConfig.token
            serverMessage = null
            serverError = null
        }
    }

    fun refreshEntries() {
        scope.launch {
            entries = withContext(Dispatchers.IO) { store.list() }
        }
    }

    fun loadConfig(entry: LocalModelEntry, config: LoadConfig) {
        errorText = null
        message = context.getString(R.string.local_models_load_started, config.modelName.ifBlank { config.modelId })
        scope.launch {
            LocalLlmClient.loadModel(app, config)
                .onFailure {
                    errorText = context.getString(
                        R.string.local_models_load_error,
                        it.message ?: it.javaClass.simpleName,
                    )
                }
            if (LocalModelStore.isWiringEnabled(app)) {
                withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
            }
        }
    }

    fun unloadActive() {
        scope.launch {
            errorText = null
            LocalLlmClient.unloadModel(app).onFailure {
                errorText = context.getString(
                    R.string.local_models_load_error,
                    it.message ?: it.javaClass.simpleName,
                )
            }
        }
    }

    fun reloadLast() {
        scope.launch {
            errorText = null
            LocalLlmClient.reloadLast(app).onFailure {
                errorText = it.message ?: it.javaClass.simpleName
            }
        }
    }

    fun deleteEntry(entry: LocalModelEntry) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { store.delete(entry.id) }
            }.onSuccess {
                refreshEntries()
                if (wiringEnabled) withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
            }.onFailure {
                errorText = context.getString(
                    R.string.local_models_delete_error,
                    it.message ?: it.javaClass.simpleName,
                )
            }
        }
    }

    fun downloadVariants(
        card: LocalModelCatalogEntry,
        variant: LocalModelVariant,
        includeVision: Boolean,
    ) {
        val key = "${card.id}:${variant.id}"
        if (downloadProgress.containsKey(key)) return
        errorText = null
        downloadErrors.remove(key)
        downloadProgress[key] = 0f
        scope.launch {
            var lastPercent = -1
            try {
                val entry = withContext(Dispatchers.IO) {
                    store.downloadCurated(card, variant, includeVision) { progress ->
                        val percent = (progress * 100).roundToInt()
                        if (percent != lastPercent) {
                            lastPercent = percent
                            scope.launch { downloadProgress[key] = progress }
                        }
                    }
                }
                message = context.getString(R.string.local_models_downloaded, entry.name)
                refreshEntries()
                if (wiringEnabled) withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
            } catch (t: Throwable) {
                downloadErrors[key] = t.message ?: t.javaClass.simpleName
            } finally {
                downloadProgress.remove(key)
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !importBusy) {
            importBusy = true
            importProgress = 0f
            errorText = null
            scope.launch {
                try {
                    var lastPercent = -1
                    val entry = withContext(Dispatchers.IO) {
                        store.importFile(uri) { progress ->
                            val percent = (progress * 100).roundToInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                scope.launch { importProgress = progress }
                            }
                        }
                    }
                    message = context.getString(R.string.local_models_import_done, entry.name)
                    refreshEntries()
                    if (wiringEnabled) withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
                } catch (t: Throwable) {
                    errorText = context.getString(
                        R.string.local_models_import_error,
                        t.message ?: t.javaClass.simpleName,
                    )
                } finally {
                    importBusy = false
                    importProgress = null
                }
            }
        }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && !importBusy) {
            importBusy = true
            importProgress = 0f
            errorText = null
            scope.launch {
                try {
                    var lastPercent = -1
                    val entry = withContext(Dispatchers.IO) {
                        store.importFolder(uri) { progress ->
                            val percent = (progress * 100).roundToInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                scope.launch { importProgress = progress }
                            }
                        }
                    }
                    message = context.getString(R.string.local_models_import_done, entry.name)
                    refreshEntries()
                    if (wiringEnabled) withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
                } catch (t: Throwable) {
                    errorText = context.getString(
                        R.string.local_models_import_error,
                        t.message ?: t.javaClass.simpleName,
                    )
                } finally {
                    importBusy = false
                    importProgress = null
                }
            }
        }
    }

    fun saveServer() {
        val port = portText.trim().toIntOrNull()
        if (port == null || port !in ServerConfig.MIN_PORT..ServerConfig.MAX_PORT) {
            serverError = context.getString(R.string.local_models_server_invalid_port)
            return
        }
        serverError = null
        serverMessage = null
        val config = ServerConfig(port = port, token = tokenText.trim())
        scope.launch {
            LocalLlmClient.configureServer(app, config)
                .onSuccess {
                    serverConfig = config
                    serverMessage = context.getString(R.string.local_models_server_saved)
                    if (LocalModelStore.isWiringEnabled(app)) {
                        withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
                    }
                }
                .onFailure {
                    serverError = it.message ?: it.javaClass.simpleName
                }
        }
    }

    SettingsSubScreen(title = stringResource(R.string.local_models_title), onBack = onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = uiState.localModelsScroll,
            contentPadding = PaddingValues(
                start = if (wide) 30.dp else 16.dp,
                end = if (wide) 26.dp else 16.dp,
                top = 4.dp,
                bottom = 28.dp,
            ),
        ) {
            item {
                LocalModelWiringCard(
                    defaults = defaults,
                    onAddDefaultSession = onAddDefaultSession,
                    onDeleteDefaultSession = onDeleteDefaultSession,
                )
            }
            item { Spacer(Modifier.height(10.dp)) }

            // ---- Active model status bar + server settings
            item {
                ActiveModelCard(
                    status = status,
                    serverConfig = serverConfig,
                    showServerSettings = showServerSettings,
                    portText = portText,
                    tokenText = tokenText,
                    serverMessage = serverMessage,
                    serverError = serverError,
                    onUnload = { unloadActive() },
                    onReload = { reloadLast() },
                    onToggleServerSettings = { showServerSettings = !showServerSettings },
                    onPortChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    onTokenChange = { tokenText = it },
                    onSaveServer = { saveServer() },
                )
            }

            errorText?.let { error ->
                item {
                    Spacer(Modifier.height(8.dp))
                    NoticeLine(error, Palette.Pink)
                }
            }
            message?.let { msg ->
                item {
                    Spacer(Modifier.height(8.dp))
                    NoticeLine(msg, Palette.Green)
                }
            }
            status.error?.takeIf { it.isNotBlank() && it != errorText }?.let { error ->
                item {
                    Spacer(Modifier.height(8.dp))
                    NoticeLine(error, Palette.Pink)
                }
            }
            status.serverError?.takeIf { it.isNotBlank() }?.let { error ->
                item {
                    Spacer(Modifier.height(8.dp))
                    NoticeLine(
                        stringResource(R.string.local_models_server_error, error),
                        Palette.Pink,
                    )
                }
            }

            item { Spacer(Modifier.height(11.dp)) }

            // ---- SAF import
            item {
                ImportModelCard(
                    importBusy = importBusy,
                    importProgress = importProgress,
                    onImportFile = { filePicker.launch(arrayOf("*/*")) },
                    onImportFolder = { folderPicker.launch(null) },
                )
            }

            item { Spacer(Modifier.height(12.dp)) }

            // ---- Search and live Hugging Face sync
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it.take(80) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = {
                            Text(
                                text = stringResource(R.string.local_models_search_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextFaint,
                            )
                        },
                        textStyle = MaterialTheme.typography.bodySmall,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        shape = RoundedCornerShape(11.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Palette.Accent,
                            unfocusedBorderColor = Palette.Border,
                            focusedContainerColor = Palette.Field,
                            unfocusedContainerColor = Palette.Field,
                            focusedTextColor = Palette.Text,
                            unfocusedTextColor = Palette.Text,
                            cursorColor = Palette.Accent,
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                    if (liveLoading) {
                        CircularProgressIndicator(
                            Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = Palette.Accent,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    PillButton(
                        label = if (liveLoading) {
                            stringResource(
                                R.string.local_models_refreshing,
                                (liveProgress * 100).roundToInt().coerceIn(0, 100),
                            )
                        } else {
                            stringResource(R.string.local_models_refresh)
                        },
                        enabled = !liveLoading,
                        onClick = { refreshLiveModels() },
                    )
                }
            }
            item { Spacer(Modifier.height(5.dp)) }
            item {
                val stamp = if (liveUpdatedAt > 0L) {
                    SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(liveUpdatedAt))
                } else {
                    ""
                }
                Text(
                    text = when {
                        liveUpdatedAt > 0L && liveFromCache ->
                            stringResource(R.string.local_models_live_cached, stamp, liveModels.size)
                        liveUpdatedAt > 0L ->
                            stringResource(R.string.local_models_live_updated, stamp, liveModels.size)
                        else -> stringResource(R.string.local_models_live_subtitle)
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.TextFaint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            liveError?.let { liveErr ->
                item {
                    Spacer(Modifier.height(4.dp))
                    NoticeLine(
                        stringResource(R.string.local_models_live_error, liveErr),
                        Palette.Pink,
                    )
                }
            }
            item { Spacer(Modifier.height(8.dp)) }

            // ---- Engine / source filters
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ChoicePill(
                        label = stringResource(R.string.local_models_filter_all),
                        selected = filter == "all",
                        onClick = { filter = "all" },
                    )
                    ChoicePill(
                        label = "llama.cpp",
                        selected = filter == "llama",
                        onClick = { filter = "llama" },
                    )
                    ChoicePill(
                        label = "LiteRT-LM",
                        selected = filter == "litert",
                        onClick = { filter = "litert" },
                    )
                    ChoicePill(
                        label = "MNN",
                        selected = filter == "mnn",
                        onClick = { filter = "mnn" },
                    )
                    ChoicePill(
                        label = "Imported",
                        selected = filter == "imported",
                        onClick = { filter = "imported" },
                    )
                }
            }
            item { Spacer(Modifier.height(10.dp)) }

            val query = searchQuery.trim().lowercase(Locale.ROOT)
            fun matchesQuery(text: String): Boolean =
                query.isEmpty() || text.lowercase(Locale.ROOT).contains(query)
            fun entryMatches(entry: LocalModelEntry): Boolean = matchesQuery(
                listOf(entry.name, entry.path, entry.engine.displayName, entry.variantLabel).joinToString(" "),
            )
            fun cardMatches(card: LocalModelCatalogEntry): Boolean = matchesQuery(
                listOf(
                    card.name,
                    card.family,
                    card.summary,
                    card.sourceUrl,
                    card.engine.displayName,
                    card.tags.joinToString(" "),
                ).joinToString(" "),
            )
            fun engineMatches(card: LocalModelCatalogEntry): Boolean = when (filter) {
                "llama" -> card.engine == EngineKind.LLAMA_CPP
                "litert" -> card.engine == EngineKind.LITERT_LM
                "mnn" -> card.engine == EngineKind.MNN
                else -> true
            }
            val curatedUrls = LocalModelsCatalog.models.map { it.sourceUrl.trimEnd('/') }.toSet()

            if (filter == "imported") {
                val importedAll = entries.filter { it.isImported }
                val imported = importedAll.filter(::entryMatches)
                when {
                    importedAll.isEmpty() -> item {
                        NoticeLine(stringResource(R.string.local_models_no_imported), Palette.TextDim)
                    }
                    imported.isEmpty() -> item {
                        NoticeLine(stringResource(R.string.local_models_no_filter), Palette.TextDim)
                    }
                    else -> {
                        item {
                            Text(
                                text = stringResource(R.string.local_models_imported_section),
                                style = MaterialTheme.typography.labelLarge,
                                color = Palette.TextDim,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }
                        items(imported.size, key = { "imported:${imported[it].id}" }) { index ->
                            val entry = imported[index]
                            ImportedModelCard(
                                entry = entry,
                                status = status,
                                onLoad = {
                                    val cfg = entry.toLoadConfig(
                                        cacheDir = if (entry.engine == EngineKind.LITERT_LM) {
                                            java.io.File(app.cacheDir, "litertlm").apply { mkdirs() }.absolutePath
                                        } else {
                                            null
                                        },
                                    )
                                    loadConfig(entry, cfg)
                                },
                                onUnload = { unloadActive() },
                                onDelete = { pendingDelete = entry },
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            } else {
                val curated = LocalModelsCatalog.models.filter { engineMatches(it) && cardMatches(it) }
                val live = liveModels.filter {
                    engineMatches(it) && cardMatches(it) && it.sourceUrl.trimEnd('/') !in curatedUrls
                }
                item {
                    Text(
                        text = stringResource(R.string.local_models_curated_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = Palette.TextDim,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                if (curated.isEmpty()) {
                    item { NoticeLine(stringResource(R.string.local_models_no_filter), Palette.TextDim) }
                } else {
                    items(curated.size, key = { "catalog:${curated[it].id}" }) { index ->
                        val card = curated[index]
                        CuratedModelCard(
                            card = card,
                            entries = entries,
                            status = status,
                            availableRamBytes = availableRamBytes,
                            availableStorageBytes = availableStorageBytes,
                            totalRamBytes = totalRamBytes,
                            downloadProgress = { c, variant ->
                                downloadProgress["${c.id}:${variant.id}"]
                            },
                            downloadError = { c, variant ->
                                downloadErrors["${c.id}:${variant.id}"]
                            },
                            onDownload = { c, variant, includeVision ->
                                downloadVariants(c, variant, includeVision)
                            },
                            onLoad = { entry, c, includeVision, contextSize, backend, precision, nCpuMoe ->
                                loadConfig(
                                    entry,
                                    entry.toLoadConfig(
                                        contextSize = contextSize,
                                        backend = backend,
                                        precision = precision,
                                        includeVision = includeVision,
                                        nCpuMoe = nCpuMoe,
                                        cacheDir = if (c.engine == EngineKind.LITERT_LM) {
                                            java.io.File(app.cacheDir, "litertlm").apply { mkdirs() }.absolutePath
                                        } else {
                                            null
                                        },
                                    ),
                                )
                            },
                            onUnload = { unloadActive() },
                            onDelete = { pendingDelete = it },
                        )
                        Spacer(Modifier.height(9.dp))
                    }
                }

                // Live Hugging Face models that are not already covered by a curated card.
                item { Spacer(Modifier.height(2.dp)) }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.local_models_live_title),
                            style = MaterialTheme.typography.labelLarge,
                            color = Palette.TextDim,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (liveLoading) {
                                stringResource(R.string.local_models_refreshing, (liveProgress * 100).roundToInt())
                            } else {
                                "${live.size}"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                            color = Palette.TextFaint,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
                when {
                    live.isEmpty() && liveLoading -> item {
                        Row(
                            modifier = Modifier.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = Palette.Accent,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    R.string.local_models_refreshing,
                                    (liveProgress * 100).roundToInt().coerceIn(0, 100),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                            )
                        }
                    }
                    live.isEmpty() -> item {
                        NoticeLine(
                            if (liveError != null) stringResource(R.string.local_models_live_none_match)
                            else stringResource(R.string.local_models_live_empty),
                            Palette.TextDim,
                        )
                    }
                    else -> items(live.size, key = { "live:${live[it].id}:${live[it].variants.first().id}" }) { index ->
                        val card = live[index]
                        CuratedModelCard(
                            card = card,
                            entries = entries,
                            status = status,
                            availableRamBytes = availableRamBytes,
                            availableStorageBytes = availableStorageBytes,
                            totalRamBytes = totalRamBytes,
                            downloadProgress = { c, variant ->
                                downloadProgress["${c.id}:${variant.id}"]
                            },
                            downloadError = { c, variant ->
                                downloadErrors["${c.id}:${variant.id}"]
                            },
                            onDownload = { c, variant, includeVision ->
                                downloadVariants(c, variant, includeVision)
                            },
                            onLoad = { entry, c, includeVision, contextSize, backend, precision, nCpuMoe ->
                                loadConfig(
                                    entry,
                                    entry.toLoadConfig(
                                        contextSize = contextSize,
                                        backend = backend,
                                        precision = precision,
                                        includeVision = includeVision,
                                        nCpuMoe = nCpuMoe,
                                        cacheDir = if (c.engine == EngineKind.LITERT_LM) {
                                            java.io.File(app.cacheDir, "litertlm").apply { mkdirs() }.absolutePath
                                        } else {
                                            null
                                        },
                                    ),
                                )
                            },
                            onUnload = { unloadActive() },
                            onDelete = { pendingDelete = it },
                        )
                        Spacer(Modifier.height(9.dp))
                    }
                }

                val imported = entries.filter { it.isImported }.filter(::entryMatches)
                if (filter == "all" && imported.isNotEmpty()) {
                    item { Spacer(Modifier.height(4.dp)) }
                    item {
                        Text(
                            text = stringResource(R.string.local_models_imported_section),
                            style = MaterialTheme.typography.labelLarge,
                            color = Palette.TextDim,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                    items(imported.size, key = { "imported-all:${imported[it].id}" }) { index ->
                        val entry = imported[index]
                        ImportedModelCard(
                            entry = entry,
                            status = status,
                            onLoad = {
                                val cfg = entry.toLoadConfig(
                                    cacheDir = if (entry.engine == EngineKind.LITERT_LM) {
                                        java.io.File(app.cacheDir, "litertlm").apply { mkdirs() }.absolutePath
                                    } else {
                                        null
                                    },
                                )
                                loadConfig(entry, cfg)
                            },
                            onUnload = { unloadActive() },
                            onDelete = { pendingDelete = entry },
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
            item { Spacer(Modifier.height(10.dp)) }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = Palette.Card,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(
                    text = stringResource(R.string.local_models_delete_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.local_models_delete_body, target.name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextDim,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    deleteEntry(target)
                }) {
                    Text(stringResource(R.string.local_models_delete), color = Palette.Pink)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.local_models_cancel), color = Palette.TextDim)
                }
            },
        )
    }
}

@Composable
private fun NoticeLine(text: String, colour: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = colour,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Palette.Card)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    )
}

@Composable
private fun ActiveModelCard(
    status: EngineStatus,
    serverConfig: ServerConfig,
    showServerSettings: Boolean,
    portText: String,
    tokenText: String,
    serverMessage: String?,
    serverError: String?,
    onUnload: () -> Unit,
    onReload: () -> Unit,
    onToggleServerSettings: () -> Unit,
    onPortChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onSaveServer: () -> Unit,
) {
    val phaseColour = when (status.phase) {
        "loaded" -> Palette.Green
        "error", "stopped" -> Palette.Pink
        "loading", "unloading" -> Palette.Yellow
        else -> Palette.TextFaint
    }
    val phaseLabel = when (status.phase) {
        "loaded" -> stringResource(R.string.local_models_phase_loaded)
        "loading" -> stringResource(R.string.local_models_phase_loading)
        "unloading" -> stringResource(R.string.local_models_phase_unloading)
        "error" -> stringResource(R.string.local_models_phase_error)
        "stopped" -> stringResource(R.string.local_models_phase_stopped)
        else -> stringResource(R.string.local_models_phase_idle)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 15.dp, vertical = 13.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.local_models_active_title),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 1.sp),
                color = Palette.TextFaint,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(phaseColour.copy(alpha = 0.14f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(
                    text = phaseLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = phaseColour,
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        if (status.isLoaded || status.phase == "loading" || status.phase == "unloading") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = status.modelName ?: status.modelId ?: stringResource(R.string.local_models_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                status.engine?.let { engine ->
                    Spacer(Modifier.width(6.dp))
                    EngineBadge(engine)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = buildString {
                    status.backend?.let { append("$it · ") }
                    if (status.contextSize > 0) append("ctx ${status.contextSize} · ")
                    append("RSS ${status.rssMb.roundToInt().coerceAtLeast(0)} MB · ")
                    append(String.format(Locale.US, "%.1f", status.tokensPerSec.coerceAtLeast(0.0)))
                    append(" tok/s")
                },
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = Palette.TextDim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .height(38.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Palette.Accent)
                        .clickable(onClick = onUnload)
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.local_models_unload),
                        style = MaterialTheme.typography.labelLarge,
                        color = Palette.OnAccent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (status.phase == "error" || status.phase == "stopped") {
                    PillButton(
                        label = stringResource(R.string.local_models_reload_last),
                        onClick = onReload,
                    )
                }
            }
            status.error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(7.dp))
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Pink,
                )
            }
            status.availableRamMb?.let { ram ->
                Spacer(Modifier.height(5.dp))
                Text(
                    text = "Available RAM ${PreflightGuard.formatBytes(ram * 1024L * 1024L)}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextFaint,
                )
            }
        } else {
            Text(
                text = when {
                    status.phase == "error" || status.phase == "stopped" ->
                        status.error ?: stringResource(R.string.local_models_no_model_loaded)
                    else -> stringResource(R.string.local_models_no_model_loaded)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (status.phase == "error" || status.phase == "stopped") Palette.Pink else Palette.TextDim,
            )
            if (status.phase == "error" || status.phase == "stopped" || status.error != null) {
                Spacer(Modifier.height(9.dp))
                Box(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.Accent)
                        .clickable(onClick = onReload)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.local_models_reload_last),
                        style = MaterialTheme.typography.labelLarge,
                        color = Palette.OnAccent,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "${stringResource(R.string.local_models_endpoint)} · ${serverConfig.endpoint}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (serverConfig.token.isBlank()) {
                        stringResource(R.string.local_models_token_none)
                    } else {
                        stringResource(R.string.local_models_token_set)
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextFaint,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            PillButton(
                label = stringResource(
                    if (showServerSettings) R.string.local_models_hide_server_settings
                    else R.string.local_models_server_settings,
                ),
                onClick = onToggleServerSettings,
            )
        }
        if (showServerSettings) {
            Spacer(Modifier.height(9.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = onPortChange,
                    modifier = Modifier.width(108.dp),
                    label = { Text(stringResource(R.string.local_models_port), style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = localFieldColours(),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(
                    value = tokenText,
                    onValueChange = onTokenChange,
                    modifier = Modifier.weight(1f),
                    label = { Text(stringResource(R.string.local_models_token), style = MaterialTheme.typography.labelSmall) },
                    placeholder = { Text(stringResource(R.string.local_models_token_hint), style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    colors = localFieldColours(),
                )
            }
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Palette.AccentSoft)
                        .clickable(onClick = onSaveServer)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.local_models_save_server),
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.Accent,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    serverMessage?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Green)
                    }
                    serverError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Pink)
                    }
                }
            }
        }
    }
}

@Composable
private fun localFieldColours() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Palette.Accent,
    unfocusedBorderColor = Palette.Border,
    focusedLabelColor = Palette.Accent,
    unfocusedLabelColor = Palette.TextFaint,
    cursorColor = Palette.Accent,
    focusedTextColor = Palette.Text,
    unfocusedTextColor = Palette.Text,
    focusedContainerColor = Palette.Field,
    unfocusedContainerColor = Palette.Field,
)

@Composable
private fun ImportModelCard(
    importBusy: Boolean,
    importProgress: Float?,
    onImportFile: () -> Unit,
    onImportFolder: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 15.dp, vertical = 13.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TermFoldIcons.FolderImport, null, tint = Palette.Accent, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.local_models_import_title),
                style = MaterialTheme.typography.bodyLarge,
                color = Palette.Text,
            )
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = stringResource(R.string.local_models_import_body),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextDim,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigActionButton(
                label = stringResource(R.string.local_models_import_file),
                enabled = !importBusy,
                primary = true,
                modifier = Modifier.weight(1f),
                onClick = onImportFile,
            )
            BigActionButton(
                label = stringResource(R.string.local_models_import_folder),
                enabled = !importBusy,
                primary = false,
                modifier = Modifier.weight(1f),
                onClick = onImportFolder,
            )
        }
        if (importBusy) {
            Spacer(Modifier.height(9.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Palette.Accent)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        R.string.local_models_importing,
                        (((importProgress ?: 0f) * 100).roundToInt()).coerceIn(0, 100),
                    ),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = Palette.TextDim,
                )
            }
        }
    }
}

@Composable
private fun ImportedModelCard(
    entry: LocalModelEntry,
    status: EngineStatus,
    onLoad: () -> Unit,
    onUnload: () -> Unit,
    onDelete: () -> Unit,
) {
    val loaded = status.isLoaded && status.modelId == entry.id
    val loading = status.phase == "loading" && status.modelId == entry.id
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    EngineBadge(entry.engine.apiLabel)
                    if (entry.supportsVision) {
                        Spacer(Modifier.width(5.dp))
                        TagPill(stringResource(R.string.local_models_vision_badge), Palette.Green)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = PreflightGuard.formatBytes(entry.sizeBytes),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                        color = Palette.TextFaint,
                    )
                }
            }
            if (!entry.exists()) {
                Text(
                    text = stringResource(R.string.local_models_delete),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.Pink,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onDelete)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
        Spacer(Modifier.height(9.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (entry.exists()) {
                if (loaded) {
                    BigActionButton(
                        label = stringResource(R.string.local_models_unload),
                        enabled = true,
                        primary = false,
                        onClick = onUnload,
                    )
                    Text(
                        text = stringResource(R.string.local_models_loaded),
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.Green,
                    )
                } else {
                    BigActionButton(
                        label = if (loading) stringResource(R.string.local_models_phase_loading)
                        else stringResource(R.string.local_models_load),
                        enabled = !loading,
                        primary = true,
                        onClick = onLoad,
                    )
                    Text(
                        text = stringResource(R.string.local_models_delete),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Pink,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onDelete)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CuratedModelCard(
    card: LocalModelCatalogEntry,
    entries: List<LocalModelEntry>,
    status: EngineStatus,
    availableRamBytes: Long,
    availableStorageBytes: Long,
    totalRamBytes: Long,
    downloadProgress: (LocalModelCatalogEntry, LocalModelVariant) -> Float?,
    downloadError: (LocalModelCatalogEntry, LocalModelVariant) -> String?,
    onDownload: (LocalModelCatalogEntry, LocalModelVariant, Boolean) -> Unit,
    onLoad: (LocalModelEntry, LocalModelCatalogEntry, Boolean, Int, BackendPreference, String, Int) -> Unit,
    onUnload: () -> Unit,
    onDelete: (LocalModelEntry) -> Unit,
) {
    var variantId by rememberSaveable(card.id) { mutableStateOf(card.variants.first().id) }
    val variant = card.variant(variantId) ?: card.variants.first()
    var includeVision by rememberSaveable(card.id) {
        mutableStateOf(card.supportsVision && card.engine == EngineKind.LITERT_LM)
    }
    var contextSize by rememberSaveable(card.id) {
        mutableStateOf(card.defaultContext.coerceIn(2048, 16384))
    }
    var backendName by rememberSaveable(card.id) { mutableStateOf(card.defaultBackend.name) }
    val backend = BackendPreference.fromKey(backendName).let { chosen ->
        when (card.engine) {
            EngineKind.LLAMA_CPP -> BackendPreference.CPU
            EngineKind.MNN -> if (chosen == BackendPreference.GPU) BackendPreference.GPU else BackendPreference.CPU
            EngineKind.LITERT_LM -> chosen
        }
    }
    var precision by rememberSaveable(card.id) { mutableStateOf("low") }
    var nCpuMoe by rememberSaveable(card.id) { mutableStateOf(0) }
    val hasMmprojOption = variant.mmprojFile != null
    val totalBytes = variant.sizeBytes +
        if (includeVision && hasMmprojOption) variant.mmprojSizeBytes else 0L
    val preflight = remember(
        totalBytes,
        contextSize,
        card.engine,
        availableRamBytes,
        availableStorageBytes,
        totalRamBytes,
    ) {
        PreflightGuard.check(
            PreflightRequest(
                modelBytes = totalBytes,
                contextSize = contextSize,
                availableRamBytes = availableRamBytes,
                availableStorageBytes = availableStorageBytes,
                kvBytesPerToken = PreflightGuard.defaultKvBytesPerToken(card.engine),
                totalRamBytes = totalRamBytes,
            ),
        )
    }
    val installed = entries.firstOrNull {
        it.curatedId == card.id && it.variantId == variant.id && it.exists()
    }
    val progress = downloadProgress(card, variant)
    val error = downloadError(card, variant)
    val loaded = installed != null && status.isLoaded && status.modelId == installed.id
    val loading = installed != null && status.phase == "loading" && status.modelId == installed.id
    val downloading = progress != null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 14.dp, vertical = 13.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = card.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = Palette.Text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    EngineBadge(card.engine.apiLabel)
                    if (card.supportsVision && card.engine == EngineKind.LITERT_LM) {
                        Spacer(Modifier.width(5.dp))
                        TagPill(stringResource(R.string.local_models_vision_badge), Palette.Green)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = PreflightGuard.formatBytes(totalBytes),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                        color = Palette.TextFaint,
                    )
                }
            }
            if (card.tags.isNotEmpty()) {
                Spacer(Modifier.width(6.dp))
                Column(horizontalAlignment = Alignment.End) {
                    card.tags.take(2).forEach { tag ->
                        TagPill(
                            tag,
                            when (tag) {
                                "Recommended", "Fast" -> Palette.Accent
                                "Vision", "Screenshot debugging" -> Palette.Green
                                "MNN" -> Palette.Purple
                                "Flagship", "Stronger coding" -> Palette.Yellow
                                else -> Palette.TextDim
                            },
                        )
                        Spacer(Modifier.height(3.dp))
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = card.summary,
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextDim,
        )

        if (card.variants.size > 1) {
            Spacer(Modifier.height(9.dp))
            Text(
                text = stringResource(R.string.local_models_variant),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
                color = Palette.TextFaint,
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                card.variants.forEach { v ->
                    val downloaded = entries.any {
                        it.curatedId == card.id && it.variantId == v.id && it.exists()
                    }
                    ChoicePill(
                        label = if (downloaded) "${v.label} ✓" else v.label,
                        selected = v.id == variant.id,
                        onClick = { variantId = v.id },
                    )
                }
            }
        }

        if (card.supportsVision) {
            Spacer(Modifier.height(4.dp))
            if (hasMmprojOption) {
                CheckRow(
                    checked = includeVision,
                    label = stringResource(R.string.local_models_vision_check),
                    onChange = { includeVision = it },
                )
            } else if (card.engine == EngineKind.LITERT_LM) {
                CheckRow(
                    checked = includeVision,
                    label = stringResource(R.string.local_models_vision_builtin),
                    onChange = { includeVision = it },
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.local_models_backend),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
            color = Palette.TextFaint,
        )
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (card.engine) {
                EngineKind.LLAMA_CPP -> {
                    ChoicePill(label = "CPU", selected = true, onClick = {})
                    ChoicePill(
                        label = "GPU (not in build)",
                        selected = false,
                        enabled = false,
                        onClick = {},
                    )
                }
                EngineKind.LITERT_LM -> {
                    listOf(
                        BackendPreference.AUTO to "Auto",
                        BackendPreference.CPU to "CPU",
                        BackendPreference.GPU to "GPU",
                        BackendPreference.NPU to "NPU",
                    ).forEach { (value, label) ->
                        ChoicePill(
                            label = label,
                            selected = backend == value,
                            onClick = { backendName = value.name },
                        )
                    }
                }
                EngineKind.MNN -> {
                    ChoicePill(
                        label = "CPU",
                        selected = backend != BackendPreference.GPU,
                        onClick = { backendName = BackendPreference.CPU.name },
                    )
                    ChoicePill(
                        label = "GPU (OpenCL)",
                        selected = backend == BackendPreference.GPU,
                        onClick = { backendName = BackendPreference.GPU.name },
                    )
                }
            }
        }
        if (card.engine == EngineKind.LLAMA_CPP) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.local_models_gpu_unsupported),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = Palette.TextFaint,
            )
        }
        if (card.engine == EngineKind.MNN) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.local_models_mnn_precision),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
                color = Palette.TextFaint,
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                listOf(
                    "low" to stringResource(R.string.local_models_precision_low),
                    "medium" to stringResource(R.string.local_models_precision_medium),
                    "high" to stringResource(R.string.local_models_precision_high),
                ).forEach { (value, label) ->
                    ChoicePill(
                        label = label,
                        selected = precision == value,
                        onClick = { precision = value },
                    )
                }
            }
        }
        if (card.engine == EngineKind.LLAMA_CPP) {
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "MoE CPU experts",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.TextFaint,
                    modifier = Modifier.weight(1f),
                )
                ChoicePill(
                    label = "Off",
                    selected = nCpuMoe == 0,
                    onClick = { nCpuMoe = 0 },
                )
                Spacer(Modifier.width(5.dp))
                ChoicePill(
                    label = "32 layers",
                    selected = nCpuMoe == 32,
                    onClick = { nCpuMoe = 32 },
                )
            }
        }

        Spacer(Modifier.height(9.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.local_models_context),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
                color = Palette.TextFaint,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.local_models_ctx_value, contextSize),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = Palette.Accent,
            )
        }
        Slider(
            value = contextSize.toFloat(),
            onValueChange = { raw ->
                contextSize = ((raw / 512f).roundToInt() * 512).coerceIn(2048, 16384)
            },
            valueRange = 2048f..16384f,
            steps = 27,
            modifier = Modifier.fillMaxWidth().height(30.dp),
            colors = SliderDefaults.colors(
                thumbColor = Palette.Accent,
                activeTrackColor = Palette.Accent,
                inactiveTrackColor = Palette.Field,
                activeTickColor = Palette.OnAccent,
                inactiveTickColor = Palette.TextFaint,
            ),
        )

        Spacer(Modifier.height(3.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(
                    if (preflight.freeSpaceOk) TermFoldIcons.CheckCircle else TermFoldIcons.Close,
                    null,
                    tint = if (preflight.freeSpaceOk) Palette.Green else Palette.Pink,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "${stringResource(R.string.local_models_preflight_space)} · " +
                        stringResource(
                            R.string.local_models_space_value,
                            PreflightGuard.formatBytes(availableStorageBytes),
                        ),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = if (preflight.freeSpaceOk) Palette.TextDim else Palette.Pink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(
                    if (preflight.availableRamOk) TermFoldIcons.CheckCircle else TermFoldIcons.Close,
                    null,
                    tint = if (preflight.availableRamOk) Palette.Green else Palette.Pink,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "${stringResource(R.string.local_models_preflight_ram)} · " +
                        stringResource(
                            R.string.local_models_ram_value,
                            PreflightGuard.formatBytes(availableRamBytes),
                        ),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = if (preflight.availableRamOk) Palette.TextDim else Palette.Pink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        preflight.warning?.let { warning ->
            Spacer(Modifier.height(4.dp))
            Text(
                text = warning,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = if (preflight.canLoad) Palette.Yellow else Palette.Pink,
            )
        }

        if (error != null) {
            Spacer(Modifier.height(5.dp))
            Text(
                text = stringResource(R.string.local_models_download_error, error),
                style = MaterialTheme.typography.labelSmall,
                color = Palette.Pink,
            )
        }

        Spacer(Modifier.height(10.dp))
        if (downloading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Palette.Accent)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        R.string.local_models_downloading,
                        (((progress ?: 0f) * 100).roundToInt()).coerceIn(0, 100),
                    ),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextDim,
                    modifier = Modifier.weight(1f),
                )
            }
        } else if (installed == null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BigActionButton(
                    label = stringResource(R.string.local_models_download),
                    enabled = preflight.canDownload,
                    primary = true,
                    onClick = { onDownload(card, variant, includeVision) },
                )
                if (!preflight.canDownload) {
                    Text(
                        text = preflight.blockReason ?: "",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = Palette.Pink,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (preflight.canDownload) {
                preflight.downloadAdvisory?.let { advisory ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = advisory,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = Palette.Yellow,
                    )
                }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loaded) {
                    BigActionButton(
                        label = stringResource(R.string.local_models_unload),
                        enabled = true,
                        primary = false,
                        onClick = onUnload,
                    )
                    Text(
                        text = stringResource(R.string.local_models_loaded),
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.Green,
                    )
                } else {
                    BigActionButton(
                        label = when {
                            loading -> stringResource(R.string.local_models_phase_loading)
                            preflight.needsLowRamConfirmation ->
                                stringResource(R.string.local_models_load_anyway)
                            else -> stringResource(R.string.local_models_load)
                        },
                        enabled = !loading && preflight.canLoad,
                        primary = true,
                        onClick = {
                            onLoad(installed, card, includeVision, contextSize, backend, precision, nCpuMoe)
                        },
                    )
                    if (!preflight.canLoad && !loading) {
                        Text(
                            text = preflight.blockReason ?: "",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = Palette.Pink,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(
                    text = stringResource(R.string.local_models_delete),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.Pink,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = { onDelete(installed) })
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
            if (status.isLoaded && !loaded) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.local_models_apply_now),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.TextFaint,
                )
            }
            if (loaded && installed != null) {
                // Model file is complete; settings changes apply on the next load.
            }
        }
    }
}

@Composable
private fun EngineBadge(label: String) {
    val colour = when (label) {
        "LiteRT-LM" -> Palette.Blue
        "MNN" -> Palette.Purple
        else -> Palette.Accent
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
        color = colour,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(colour.copy(alpha = 0.14f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun TagPill(text: String, colour: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
        color = colour,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(colour.copy(alpha = 0.12f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun ChoicePill(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val background = when {
        selected -> Palette.AccentSoft
        else -> Palette.Field
    }
    val foreground = when {
        selected -> Palette.Accent
        enabled -> Palette.TextDim
        else -> Palette.TextFaint.copy(alpha = 0.55f)
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
        color = foreground,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(background)
            .border(
                width = 1.dp,
                color = if (selected) Palette.Accent.copy(alpha = 0.55f) else Color.Transparent,
                shape = RoundedCornerShape(9.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun CheckRow(
    checked: Boolean,
    label: String,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { onChange(!checked) }
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(17.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(if (checked) Palette.Accent else Palette.Field)
                .border(
                    1.dp,
                    if (checked) Palette.Accent else Palette.Border,
                    RoundedCornerShape(5.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(TermFoldIcons.Check, null, tint = Palette.OnAccent, modifier = Modifier.size(12.dp))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextDim,
        )
    }
}

@Composable
private fun BigActionButton(
    label: String,
    enabled: Boolean,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val background = when {
        !enabled -> Palette.Field
        primary -> Palette.Accent
        else -> Palette.Field
    }
    val foreground = when {
        !enabled -> Palette.TextFaint
        primary -> Palette.OnAccent
        else -> Palette.Text
    }
    Box(
        modifier = modifier
            .height(38.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(background)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PillButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (enabled) Palette.AccentSoft else Palette.Field)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
            color = if (enabled) Palette.Accent else Palette.TextFaint,
            maxLines = 1,
        )
    }
}

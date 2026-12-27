package com.termfold.app.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termfold.app.R
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.SessionKind
import com.termfold.app.llm.BackendPreference
import com.termfold.app.llm.ContextPolicy
import com.termfold.app.llm.EngineKind
import com.termfold.app.llm.EngineStatus
import com.termfold.app.llm.EntryRuntimeProfile
import com.termfold.app.llm.EntryRuntimeProfiles
import com.termfold.app.llm.HuggingFaceCatalog
import com.termfold.app.llm.LlamaRuntimeCapabilities
import com.termfold.app.llm.LoadConfig
import com.termfold.app.llm.LocalEngineBackend
import com.termfold.app.llm.LocalLlmClient
import com.termfold.app.llm.LocalLlmError
import com.termfold.app.llm.LocalLlmErrors
import com.termfold.app.llm.LocalLlmStateStore
import com.termfold.app.llm.LocalModelCatalogEntry
import com.termfold.app.llm.LocalModelEntry
import com.termfold.app.llm.LocalModelStatusIndicator
import com.termfold.app.llm.LocalModelStore
import com.termfold.app.llm.LocalModelVariant
import com.termfold.app.llm.LocalModelsCatalog
import com.termfold.app.llm.LocalWiring
import com.termfold.app.llm.ModelFamilyGroup
import com.termfold.app.llm.ModelFamilyGrouping
import com.termfold.app.llm.ModelRuntimeSettings
import com.termfold.app.llm.MoeDetector
import com.termfold.app.llm.NpuRuntime
import com.termfold.app.llm.OpenAiProtocol
import com.termfold.app.llm.OpenClRuntime
import com.termfold.app.llm.PreflightGuard
import com.termfold.app.llm.PreflightRequest
import com.termfold.app.llm.ResolvedModelRuntimeSettings
import com.termfold.app.llm.RuntimeSettingsKeys
import com.termfold.app.llm.RuntimeSettingsResolver
import com.termfold.app.llm.RuntimeSettingsStore
import com.termfold.app.llm.ServerConfig
import com.termfold.app.llm.activeModelBackendLine
import com.termfold.app.llm.asManualUnloadStopped
import com.termfold.app.llm.errorReport
import com.termfold.app.llm.serverErrorReport
import com.termfold.app.llm.resolvedBackendReason
import com.termfold.app.llm.staleLoadingNotice
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    val canReload: Boolean = false,
)

private suspend fun readSnapshot(context: Context): LocalModelsSnapshot {
    val app = context.applicationContext
    return withContext(Dispatchers.IO) {
        val live = LocalLlmStateStore.refresh(app)
        LocalModelsSnapshot(
            entries = LocalModelStore(app).list(),
            status = live.effectiveStatus,
            server = LocalModelStore.readServerConfig(app),
            wiringEnabled = live.localModeOn,
            availableRamBytes = PreflightGuard.availableRamBytes(app),
            availableStorageBytes = PreflightGuard.availableStorageBytes(
                app,
                if (LocalModelStore.hasStoragePermission(app)) {
                    LocalModelStore.forgeRoot(app)
                } else {
                    LocalModelStore.modelsDir(app)
                },
            ),
            totalRamBytes = PreflightGuard.totalRamBytes(app),
            canReload = LocalModelStore.readLastLoad(app) != null,
        )
    }
}

/**
 * 1-Tap "Use Local Model": wires OpenCode, Pi and Repair Agent to the loaded local model and the
 * loopback OpenAI server, and adds the matching default-session presets.
 */
/** Minimum time the disabled "Unloading..." action stays visible after a manual unload tap. */
private const val MIN_UNLOADING_MS = 350L

@Composable
internal fun LocalModelWiringCard(
    defaults: List<DefaultSession>,
    onAddDefaultSession: (String, String, SessionKind, String) -> Unit,
    onDeleteDefaultSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenLocalModels: (() -> Unit)? = null,
    statusOverride: EngineStatus? = null,
    wiringOverride: Boolean? = null,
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
    var noticeError by remember { mutableStateOf<LocalLlmError?>(null) }
    val shownStatus = statusOverride ?: status
    val shownEnabled = wiringOverride ?: enabled

    LaunchedEffect(Unit) {
        while (isActive) {
            val snapshot = withContext(Dispatchers.IO) {
                val live = LocalLlmStateStore.refresh(app)
                LocalModelsSnapshot(
                    entries = LocalModelStore(app).list(),
                    status = live.effectiveStatus,
                    server = LocalModelStore.readServerConfig(app),
                    wiringEnabled = live.localModeOn,
                    availableRamBytes = 0L,
                    availableStorageBytes = 0L,
                )
            }
            status = snapshot.status
            server = snapshot.server
            entries = snapshot.entries
            enabled = snapshot.wiringEnabled
            if (status.isLoaded) noticeError = null
            delay(1200)
        }
    }

    fun setWiring(enable: Boolean) {
        if (busy) return
        if (enable && !shownStatus.isLoaded) {
            notice = context.getString(R.string.local_models_use_need_loaded)
            noticeError = null
            return
        }
        busy = true
        noticeError = null
        scope.launch {
            try {
                if (enable) {
                    val current = withContext(Dispatchers.IO) {
                        val store = LocalModelStore(app)
                        val entriesNow = store.list()
                        val statusNow = LocalModelStore.readStatusLive(app)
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
                    noticeError = null
                } else {
                    withContext(Dispatchers.IO) { LocalWiring.disable(app) }
                    val presetNames = LocalWiring.presets("local-model").map { it.name }.toSet()
                    defaults.filter { it.name in presetNames }.forEach { onDeleteDefaultSession(it.id) }
                    enabled = false
                    notice = context.getString(R.string.local_models_wiring_off)
                    noticeError = null
                }
            } catch (t: Throwable) {
                notice = null
                noticeError = LocalLlmErrors.fromThrowable(
                    t,
                    context.getString(R.string.local_models_wiring_summary),
                )
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = modifier
            .localCard(active = shownEnabled || shownStatus.isLoaded)
            .padding(horizontal = 13.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TermFoldIcons.Sparkle, null, tint = Palette.Accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = stringResource(
                    if (shownEnabled) R.string.local_models_use_on_title else R.string.local_models_use_title,
                ),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .height(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (shownEnabled) Palette.Field else Palette.Accent)
                    .border(
                        1.dp,
                        if (shownEnabled) Palette.BorderSoft else Color.Transparent,
                        RoundedCornerShape(9.dp),
                    )
                    .clickable(enabled = !busy, onClick = { setWiring(!shownEnabled) })
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        Modifier.size(13.dp),
                        strokeWidth = 2.dp,
                        color = if (shownEnabled) Palette.TextDim else Palette.OnAccent,
                    )
                } else {
                    Text(
                        text = stringResource(
                            if (shownEnabled) R.string.local_models_use_turn_off else R.string.local_models_use_turn_on,
                        ),
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                        color = if (shownEnabled) Palette.Text else Palette.OnAccent,
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (shownStatus.isLoaded) {
                    "${shownStatus.modelName ?: shownStatus.modelId} · ${shownStatus.engine ?: "local"} · " +
                        PreflightGuard.formatRssShort(shownStatus.rssMb)
                } else if (shownStatus.phase == "loading") {
                    stringResource(R.string.local_models_phase_loading)
                } else {
                    stringResource(R.string.local_models_no_model_loaded)
                },
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = if (shownStatus.isLoaded) Palette.Green else Palette.TextFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onOpenLocalModels != null && !shownEnabled) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.local_models_open),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.Accent,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .clickable(onClick = onOpenLocalModels)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }
        if (shownEnabled) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = "${stringResource(R.string.local_models_wired_line)} · ${server.baseUrl}",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 9.sp),
                color = Palette.Accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        notice?.let {
            Spacer(Modifier.height(3.dp))
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = Palette.TextDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        noticeError?.let {
            Spacer(Modifier.height(5.dp))
            ErrorNoticeLine(it)
        }
    }
}

/** Settings > Local Models: isolated offline coding engines, downloads, SAF import and server. */
@Composable
fun LocalModelsScreen(
    defaults: List<DefaultSession>,
    onAddDefaultSession: (String, String, SessionKind, String) -> Unit,
    onDeleteDefaultSession: (String) -> Unit,
    onSyncLocalPresets: (String) -> Unit = {},
    uiState: SettingsUiState,
    onBack: () -> Unit,
    wide: Boolean = false,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val store = remember { LocalModelStore(app) }
    val runtimeSettingsStore = remember(app) { RuntimeSettingsStore(app) }
    var runtimeSettings by remember(app) {
        mutableStateOf(runCatching { runtimeSettingsStore.load() }.getOrDefault(emptyMap()))
    }
    val runtimeSettingsWriteLock = remember { Mutex() }

    var entries by remember { mutableStateOf<List<LocalModelEntry>>(emptyList()) }
    var status by remember { mutableStateOf(EngineStatus()) }
    var serverConfig by remember { mutableStateOf(ServerConfig()) }
    var wiringEnabled by remember { mutableStateOf(false) }
    var availableRamBytes by remember { mutableStateOf(0L) }
    var availableStorageBytes by remember { mutableStateOf(0L) }
    var totalRamBytes by remember { mutableStateOf(0L) }
    var filter by rememberSaveable { mutableStateOf("all") }
    var message by remember { mutableStateOf<String?>(null) }
    var loadingMessage by remember { mutableStateOf<String?>(null) }
    var loadingBaselineStatus by remember { mutableStateOf<EngineStatus?>(null) }
    var errorText by remember { mutableStateOf<LocalLlmError?>(null) }
    // Load/unload/reload failures belong to ACTIVE MODEL, never to the page-level notice slot.
    var activeError by remember { mutableStateOf<LocalLlmError?>(null) }
    val downloadProgress = remember { mutableStateMapOf<String, Float>() }
    val downloadErrors = remember { mutableStateMapOf<String, LocalLlmError>() }
    var importBusy by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf<Float?>(null) }
    var pendingDelete by remember { mutableStateOf<LocalModelEntry?>(null) }
    var showServerSettings by rememberSaveable { mutableStateOf(false) }
    var portText by rememberSaveable { mutableStateOf("11435") }
    var tokenText by rememberSaveable { mutableStateOf("") }
    var serverMessage by remember { mutableStateOf<String?>(null) }
    var serverError by remember { mutableStateOf<LocalLlmError?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var liveModels by remember { mutableStateOf<List<LocalModelCatalogEntry>>(emptyList()) }
    var liveLoading by remember { mutableStateOf(false) }
    var liveProgress by remember { mutableStateOf(0f) }
    var liveError by remember { mutableStateOf<LocalLlmError?>(null) }
    var liveUpdatedAt by remember { mutableStateOf(0L) }
    var liveFromCache by remember { mutableStateOf(false) }
    var directModels by remember { mutableStateOf<List<LocalModelCatalogEntry>>(emptyList()) }
    var directLoading by remember { mutableStateOf(false) }
    var directProgress by remember { mutableStateOf(0f) }
    var directError by remember { mutableStateOf<LocalLlmError?>(null) }
    var directQuery by remember { mutableStateOf("") }
    var hasStorageAccess by remember { mutableStateOf(LocalModelStore.hasStoragePermission(app)) }
    var scanningExternal by remember { mutableStateOf(false) }
    var rescanPending by remember { mutableStateOf(false) }
    var canReload by remember { mutableStateOf(false) }
    // Manual unload is optimistic + sticky until a fresh Load starts: stale /health snapshots
    // must never snap ACTIVE MODEL back to Running while the native engine tears down.
    var unloading by remember { mutableStateOf(false) }
    var optimisticUnload by remember { mutableStateOf(false) }
    // ACTIVE MODEL card, Tune state and terminal status share this exact live StateFlow.
    val sharedLlmState by LocalLlmStateStore.state.collectAsStateWithLifecycle()
    LaunchedEffect(sharedLlmState.updatedAt) {
        if (sharedLlmState.updatedAt > 0L && !optimisticUnload && !unloading) {
            status = sharedLlmState.effectiveStatus
            wiringEnabled = sharedLlmState.localModeOn
        }
    }
    val runtimeCaps = remember(app) {
        val openCl = OpenClRuntime.detectDevice()
        val nativeLibs = runCatching {
            java.io.File(app.applicationInfo.nativeLibraryDir).listFiles()
                ?.map { it.name }
                .orEmpty()
        }.getOrDefault(emptyList())
        val npu = NpuRuntime.detect(extraNativeLibs = nativeLibs)
        LlamaRuntimeCapabilities(
            openClAvailable = openCl.openClAvailable,
            adreno = openCl.adreno,
            npuAvailable = npu,
            openClNote = openCl.note,
            npuNote = NpuRuntime.explanation(npu, EngineKind.LITERT_LM),
        )
    }

    fun applySnapshot(snapshot: LocalModelsSnapshot) {
        val incoming = snapshot.status
        val newLoadStarted = incoming.phase == "loading" && !incoming.userRequestedUnload
        if (newLoadStarted) optimisticUnload = false
        // While a manual unload is pending/sticky, ignore stale Running/Loading snapshots (and
        // transitional unloading statuses) that were read before the engine stopped.
        val ignoreStatus = optimisticUnload && !newLoadStarted &&
            !(incoming.userRequestedUnload && incoming.phase == "stopped")
        val becameLoaded = !status.isLoaded && !ignoreStatus && incoming.isLoaded
        entries = snapshot.entries
        if (!ignoreStatus) status = incoming
        serverConfig = snapshot.server
        if (!optimisticUnload) wiringEnabled = snapshot.wiringEnabled
        LocalLlmStateStore.publish(
            status = if (ignoreStatus) status else incoming,
            localModeOn = if (optimisticUnload) wiringEnabled else snapshot.wiringEnabled,
        )
        availableRamBytes = snapshot.availableRamBytes
        availableStorageBytes = snapshot.availableStorageBytes
        totalRamBytes = snapshot.totalRamBytes
        canReload = snapshot.canReload
        if (becameLoaded) {
            // Live /health confirmed Running: stale load errors are no longer valid.
            errorText = null
            activeError = null
            serverError = null
            serverMessage = null
            runCatching { com.termfold.app.llm.LocalLlmMonitor.cancelRecovery(app) }
        }
        // The pre-load snapshot must not clear the optimistic Loading banner before the service
        // has acknowledged the request (for example a stopped/loaded snapshot read while the
        // ACTION_LOAD intent is still queued).
        val snapshotFreshForLoad = loadingBaselineStatus == null || incoming != loadingBaselineStatus
        val terminalPhase = !ignoreStatus && snapshotFreshForLoad &&
            (incoming.isLoaded || incoming.phase == "loaded" ||
                incoming.phase == "stopped" || incoming.phase == "error")
        if (terminalPhase) {
            message = staleLoadingNotice(incoming.phase, incoming.isLoaded, message, loadingMessage)
            loadingMessage = null
            loadingBaselineStatus = null
        }
    }

    fun scanExternalModels(announce: Boolean = false) {
        if (scanningExternal) {
            rescanPending = true
            return
        }
        if (!LocalModelStore.hasStoragePermission(app)) {
            hasStorageAccess = false
            return
        }
        hasStorageAccess = true
        scanningExternal = true
        scope.launch {
            try {
                val catalog = LocalModelsCatalog.models + liveModels + directModels
                val found = withContext(Dispatchers.IO) { store.scanExternal(catalog) }
                entries = withContext(Dispatchers.IO) { store.list() }
                runCatching { applySnapshot(readSnapshot(context)) }
                if (announce) {
                    message = context.getString(R.string.local_models_storage_scanned, found.size)
                }
            } catch (t: Throwable) {
                if (announce) {
                    errorText = LocalLlmErrors.fromThrowable(
                        t,
                        context.getString(R.string.local_models_storage_scan_summary),
                    )
                }
            } finally {
                scanningExternal = false
                if (rescanPending) {
                    rescanPending = false
                    scanExternalModels(announce = false)
                }
            }
        }
    }

    fun searchHuggingFaceGguf() {
        val query = searchQuery.trim()
        if (query.length < 2 || directLoading) return
        directLoading = true
        directProgress = 0f
        directError = null
        scope.launch {
            try {
                val result = HuggingFaceCatalog.searchGguf(query) { progress ->
                    scope.launch { directProgress = progress.coerceIn(0f, 1f) }
                }
                directModels = result
                directQuery = query
                if (result.isNotEmpty() && hasStorageAccess) scanExternalModels(announce = false)
            } catch (t: Throwable) {
                directError = LocalLlmErrors.fromThrowable(
                    t,
                    context.getString(R.string.local_models_hf_search_summary),
                )
            } finally {
                directLoading = false
            }
        }
    }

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
                if (result.isNotEmpty() && hasStorageAccess) scanExternalModels(announce = false)
            } catch (t: Throwable) {
                liveError = LocalLlmErrors.fromThrowable(
                    t,
                    context.getString(R.string.local_models_live_summary),
                )
            } finally {
                liveLoading = false
            }
        }
    }

    val storageSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val granted = LocalModelStore.hasStoragePermission(app)
        hasStorageAccess = granted
        if (granted) {
            message = context.getString(R.string.local_models_storage_granted)
            scanExternalModels(announce = true)
        }
    }
    val legacyStorageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val granted = result.values.any { it } || LocalModelStore.hasStoragePermission(app)
        hasStorageAccess = granted
        if (granted) {
            message = context.getString(R.string.local_models_storage_granted)
            scanExternalModels(announce = true)
        }
    }

    fun requestStorageAccess() {
        val report = { t: Throwable ->
            LocalLlmErrors.fromThrowable(
                t,
                context.getString(R.string.local_models_storage_permission_summary),
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = LocalModelStore.storagePermissionIntent(app)
            if (intent != null) {
                runCatching { storageSettingsLauncher.launch(intent) }
                    .onFailure { errorText = report(it) }
            }
        } else {
            runCatching {
                legacyStorageLauncher.launch(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ),
                )
            }.onFailure { errorText = report(it) }
        }
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            runCatching { applySnapshot(readSnapshot(context)) }
            val granted = LocalModelStore.hasStoragePermission(app)
            if (granted != hasStorageAccess) {
                hasStorageAccess = granted
                if (granted) scanExternalModels(announce = false)
            }
            delay(1000)
        }
    }
    LaunchedEffect(Unit) {
        if (LocalModelStore.hasStoragePermission(app)) {
            hasStorageAccess = true
            scanExternalModels(announce = false)
            runCatching { applySnapshot(readSnapshot(context)) }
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
            if (hasStorageAccess) scanExternalModels(announce = false)
        }
        if (cached.entries.isEmpty()) refreshLiveModels()
    }
    val runningOrLoading = status.phase == "loading" || status.isLoaded
    LaunchedEffect(runningOrLoading) {
        if (runningOrLoading) {
            runCatching { com.termfold.app.llm.LocalLlmMonitor.cancelRecovery(app) }
        }
    }
    LaunchedEffect(status.isLoaded, status.modelId, status.contextSize, wiringEnabled) {
        if (wiringEnabled && status.isLoaded) {
            val modelId = LocalWiring.selectedModelId(status, entries)
            if (modelId.isNotBlank()) {
                withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
                onSyncLocalPresets(modelId)
            }
        }
    }
    LaunchedEffect(status.phase) {
        if (status.phase == "loading" || status.phase == "loaded" || status.phase == "error") {
            // Reconcile as soon as a load finishes or fails so ACTIVE MODEL reflects live /health.
            runCatching { applySnapshot(readSnapshot(context)) }
        }
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    runCatching { applySnapshot(readSnapshot(context)) }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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

    fun updateRuntimeSettings(
        key: String,
        transform: (ModelRuntimeSettings) -> ModelRuntimeSettings,
    ) {
        if (key.isBlank()) return
        val updated = transform(runtimeSettings[key] ?: ModelRuntimeSettings())
        val next = if (updated.isDefault) runtimeSettings - key else runtimeSettings + (key to updated)
        runtimeSettings = next
        scope.launch(Dispatchers.IO) {
            runtimeSettingsWriteLock.withLock {
                runCatching { runtimeSettingsStore.replaceAll(next) }
            }
        }
    }

    fun loadConfig(entry: LocalModelEntry, config: LoadConfig) {
        errorText = null
        activeError = null
        unloading = false
        optimisticUnload = false
        runCatching { com.termfold.app.llm.LocalLlmMonitor.cancelRecovery(app) }
        val modelLabel = config.modelName.ifBlank { config.modelId }
        val loading = context.getString(R.string.local_models_load_started, modelLabel)
        loadingBaselineStatus = status
        loadingMessage = loading
        message = loading
        scope.launch {
            LocalLlmClient.loadModel(app, config)
                .onSuccess {
                    runCatching { applySnapshot(readSnapshot(context)) }
                }
                .onFailure {
                    if (message == loadingMessage) message = null
                    loadingMessage = null
                    loadingBaselineStatus = null
                    activeError = LocalLlmErrors.fromThrowable(
                        it,
                        context.getString(R.string.local_models_load_summary, modelLabel),
                    )
                }
            if (LocalModelStore.isWiringEnabled(app)) {
                withContext(Dispatchers.IO) { runCatching { LocalWiring.syncIfEnabled(app) } }
            }
        }
    }

    fun unloadActive() {
        if (unloading) return
        val startedAt = SystemClock.elapsedRealtime()
        unloading = true
        optimisticUnload = true
        errorText = null
        loadingMessage = null
        loadingBaselineStatus = null
        activeError = null
        message = context.getString(R.string.local_models_unloaded_ram_freed)
        // Flip the whole screen immediately: ACTIVE MODEL -> Stopped, Use Local Model OFF,
        // No model loaded, model cards Unload -> Load; /health polling cannot undo this.
        status = status.asManualUnloadStopped()
        wiringEnabled = false
        LocalLlmStateStore.publish(
            status = status,
            localModeOn = false,
            serviceAlive = false,
        )
        scope.launch {
            var failed = false
            LocalLlmClient.unloadModel(app).onFailure {
                failed = true
                message = null
                activeError = LocalLlmErrors.fromThrowable(
                    it,
                    context.getString(R.string.local_models_unload_summary),
                )
            }
            // Keep the disabled "Unloading..." state visible briefly even though IPC returns
            // as soon as the intent is queued and the isolated process frees memory asynchronously.
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (elapsed < MIN_UNLOADING_MS) delay(MIN_UNLOADING_MS - elapsed)
            if (failed) optimisticUnload = false
            unloading = false
            runCatching { applySnapshot(readSnapshot(context)) }
        }
    }

    fun reloadLast() {
        if (!canReload || unloading) return
        errorText = null
        activeError = null
        optimisticUnload = false
        unloading = false
        runCatching { com.termfold.app.llm.LocalLlmMonitor.cancelRecovery(app) }
        scope.launch {
            LocalLlmClient.reloadLast(app).onFailure {
                activeError = LocalLlmErrors.fromThrowable(
                    it,
                    context.getString(R.string.local_models_reload_summary),
                )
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
                errorText = LocalLlmErrors.fromThrowable(
                    it,
                    context.getString(R.string.local_models_delete_summary, entry.name),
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
                downloadErrors[key] = LocalLlmErrors.fromThrowable(
                    t,
                    context.getString(R.string.local_models_download_summary, card.name),
                )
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
                    errorText = LocalLlmErrors.fromThrowable(
                        t,
                        context.getString(R.string.local_models_import_summary),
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
                    errorText = LocalLlmErrors.fromThrowable(
                        t,
                        context.getString(R.string.local_models_import_summary),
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
            serverError = LocalLlmErrors.friendly(
                context.getString(R.string.local_models_server_invalid_port),
            )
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
                    serverError = LocalLlmErrors.fromThrowable(
                        it,
                        context.getString(R.string.local_models_server_save_summary),
                    )
                }
        }
    }

    fun loadReadyEntry(entry: LocalModelEntry) {
        val catalog = LocalModelsCatalog.models + liveModels + directModels
        val profile = EntryRuntimeProfiles.profile(
            entry = entry,
            catalog = catalog,
            totalRamBytes = totalRamBytes,
            availableStorageBytes = availableStorageBytes,
            npuAvailable = runtimeCaps.npuAvailable,
        )
        val resolved = EntryRuntimeProfiles.resolve(profile, runtimeSettings[profile.key])
        loadConfig(
            entry,
            entry.toLoadConfig(
                contextSize = resolved.contextSize,
                backend = resolved.hardwareMode,
                precision = resolved.precision,
                includeVision = resolved.includeVision && profile.visionAvailable,
                kvCacheType = if (
                    resolved.hardwareMode == BackendPreference.GPU ||
                    resolved.hardwareMode == BackendPreference.HYBRID
                ) {
                    "f16"
                } else {
                    "q8_0"
                },
                nCpuMoe = resolved.nCpuMoe,
                cacheDir = if (entry.engine == EngineKind.LITERT_LM) {
                    LocalModelStore.liteRtCacheDir(app)
                } else {
                    null
                },
                moeStreaming = resolved.moeStreaming,
                isMoe = profile.isMoe,
                moeCacheMib = resolved.moeCacheMib,
                cacheReuse = 256,
                cacheRamMib = 1024,
                thinkingMode = resolved.thinkingMode,
                speculativeDecoding = resolved.speculativeDecoding,
                maxNumTokens = if (entry.engine == EngineKind.LITERT_LM) {
                    ContextPolicy.clampLiteRtMaxTokens(resolved.contextSize)
                } else {
                    null
                },
            ),
        )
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
                    statusOverride = status,
                    wiringOverride = if (optimisticUnload || unloading) false else null,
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
                    actionError = activeError,
                    onUnload = { unloadActive() },
                    onReload = { reloadLast() },
                    unloading = unloading,
                    canReload = canReload,
                    onToggleServerSettings = { showServerSettings = !showServerSettings },
                    onPortChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    onTokenChange = { tokenText = it },
                    onSaveServer = { saveServer() },
                )
            }

            errorText?.let { error ->
                item {
                    Spacer(Modifier.height(8.dp))
                    ErrorNoticeLine(error)
                }
            }
            message?.let { msg ->
                item {
                    Spacer(Modifier.height(8.dp))
                    NoticeLine(msg, Palette.Green)
                }
            }
            status.serverErrorReport()?.let { error ->
                item {
                    Spacer(Modifier.height(8.dp))
                    ErrorNoticeLine(error)
                }
            }

            if (!hasStorageAccess || scanningExternal) {
                item {
                    Spacer(Modifier.height(10.dp))
                    StorageAccessCard(
                        hasAccess = hasStorageAccess,
                        scanning = scanningExternal,
                        onGrant = { requestStorageAccess() },
                    )
                }
            }

            item { Spacer(Modifier.height(10.dp)) }

            // ---- SAF zero-copy import + external scan
            item {
                ImportModelCard(
                    importBusy = importBusy,
                    importProgress = importProgress,
                    hasStorageAccess = hasStorageAccess,
                    scanningExternal = scanningExternal,
                    onImportFile = { filePicker.launch(arrayOf("*/*")) },
                    onImportFolder = { folderPicker.launch(null) },
                    onRescan = { scanExternalModels(announce = true) },
                )
            }

            item { Spacer(Modifier.height(10.dp)) }

            // ---- Search, live Hugging Face sync and direct GGUF search
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = {
                            searchQuery = it.take(80)
                            if (it.isBlank()) directModels = emptyList()
                        },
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
            if (searchQuery.trim().length >= 2) {
                item { Spacer(Modifier.height(6.dp)) }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PillButton(
                            label = if (directLoading) {
                                stringResource(
                                    R.string.local_models_hf_searching,
                                    (directProgress * 100).roundToInt().coerceIn(0, 100),
                                )
                            } else {
                                stringResource(R.string.local_models_hf_search)
                            },
                            enabled = !directLoading,
                            onClick = { searchHuggingFaceGguf() },
                        )
                        if (directLoading) {
                            Spacer(Modifier.width(8.dp))
                            CircularProgressIndicator(
                                Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Palette.Accent,
                            )
                        }
                    }
                }
            } else if (searchQuery.trim().length == 1) {
                item { Spacer(Modifier.height(4.dp)) }
                item {
                    Text(
                        text = stringResource(R.string.local_models_hf_search_short),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = Palette.TextFaint,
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
            if (directQuery.isNotBlank() && !directLoading) {
                item {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.local_models_hf_search_results, directModels.size),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontFamily = Mono),
                        color = Palette.TextDim,
                    )
                }
            }
            liveError?.let { liveErr ->
                item {
                    Spacer(Modifier.height(4.dp))
                    ErrorNoticeLine(liveErr)
                }
            }
            directError?.let { err ->
                item {
                    Spacer(Modifier.height(4.dp))
                    ErrorNoticeLine(err)
                }
            }
            item { Spacer(Modifier.height(8.dp)) }

            // ---- Engine / ready filters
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
                        label = stringResource(R.string.local_models_downloaded_ready),
                        selected = filter == "ready",
                        onClick = { filter = "ready" },
                    )
                }
            }
            item { Spacer(Modifier.height(10.dp)) }

            val query = searchQuery.trim().lowercase(Locale.ROOT)
            fun matchesQuery(text: String): Boolean =
                query.isEmpty() || text.lowercase(Locale.ROOT).contains(query)
            fun entryMatches(entry: LocalModelEntry): Boolean = matchesQuery(
                listOf(
                    entry.name,
                    entry.path,
                    entry.engine.displayName,
                    entry.variantLabel,
                    entry.family,
                    entry.quant,
                ).joinToString(" "),
            )
            fun cardMatches(card: LocalModelCatalogEntry): Boolean = matchesQuery(
                listOf(
                    card.id,
                    card.name,
                    card.family,
                    card.summary,
                    card.sourceUrl,
                    card.engine.displayName,
                    card.tags.joinToString(" "),
                    card.variants.joinToString(" ") { it.label },
                ).joinToString(" "),
            )
            fun engineMatches(card: LocalModelCatalogEntry): Boolean = when (filter) {
                "llama" -> card.engine == EngineKind.LLAMA_CPP
                "litert" -> card.engine == EngineKind.LITERT_LM
                "mnn" -> card.engine == EngineKind.MNN
                else -> true
            }

            val catalogPool = LocalModelsCatalog.models + liveModels + directModels
            val readyEntries = LocalModelStore.readyEntries(entries)
                .filter(::entryMatches)

            if (filter == "ready") {
                val readyAll = LocalModelStore.readyEntries(entries)
                when {
                    readyAll.isEmpty() -> item {
                        NoticeLine(stringResource(R.string.local_models_ready_empty), Palette.TextDim)
                    }
                    readyEntries.isEmpty() -> item {
                        NoticeLine(stringResource(R.string.local_models_no_filter), Palette.TextDim)
                    }
                    else -> {
                        item {
                            ReadyHeader(
                                count = readyEntries.size,
                                scanning = scanningExternal,
                                canScan = hasStorageAccess,
                                onRescan = { scanExternalModels(announce = true) },
                            )
                        }
                        items(readyEntries.size, key = { "ready:${readyEntries[it].id}" }) { index ->
                            val entry = readyEntries[index]
                            ImportedModelCard(
                                entry = entry,
                                status = status,
                                catalog = catalogPool,
                                runtimeSettings = runtimeSettings,
                                availableRamBytes = availableRamBytes,
                                availableStorageBytes = availableStorageBytes,
                                totalRamBytes = totalRamBytes,
                                runtimeCaps = runtimeCaps,
                                onUpdateRuntimeSettings = ::updateRuntimeSettings,
                                unloading = unloading,
                                onLoad = { loadReadyEntry(entry) },
                                onUnload = { unloadActive() },
                                onDelete = { pendingDelete = entry },
                            )
                            Spacer(Modifier.height(10.dp))
                        }
                    }
                }
            } else {
                val deviceFiltered = ModelFamilyGrouping.sanitize(catalogPool).filter { card ->
                    engineMatches(card) && cardMatches(card) &&
                        ModelFamilyGrouping.fittingVariants(
                            entry = card,
                            totalRamBytes = totalRamBytes,
                            availableStorageBytes = availableStorageBytes,
                            includeMmproj = false,
                        ).isNotEmpty()
                }
                val groups = ModelFamilyGrouping.group(deviceFiltered)
                item {
                    Text(
                        text = stringResource(R.string.local_models_curated_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = Palette.TextDim,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                if (groups.isEmpty()) {
                    item { NoticeLine(stringResource(R.string.local_models_no_filter), Palette.TextDim) }
                } else {
                    items(groups.size, key = { "family:${groups[it].key}" }) { index ->
                        val group = groups[index]
                        FamilyModelCard(
                            group = group,
                            entries = entries,
                            status = status,
                            availableRamBytes = availableRamBytes,
                            availableStorageBytes = availableStorageBytes,
                            totalRamBytes = totalRamBytes,
                            runtimeCaps = runtimeCaps,
                            downloadProgress = { c, variant ->
                                downloadProgress["${c.id}:${variant.id}"]
                            },
                            downloadError = { c, variant ->
                                downloadErrors["${c.id}:${variant.id}"]
                            },
                            onDownload = { c, variant, includeVision ->
                                downloadVariants(c, variant, includeVision)
                            },
                            onLoad = { entry, c, resolved, includeVision, isMoe ->
                                loadConfig(
                                    entry,
                                    entry.toLoadConfig(
                                        contextSize = resolved.contextSize,
                                        backend = resolved.hardwareMode,
                                        precision = resolved.precision,
                                        includeVision = includeVision,
                                        nCpuMoe = resolved.nCpuMoe,
                                        kvCacheType = if (resolved.hardwareMode == BackendPreference.GPU || resolved.hardwareMode == BackendPreference.HYBRID) "f16" else "q8_0",
                                        cacheDir = if (c.engine == EngineKind.LITERT_LM) {
                                            LocalModelStore.liteRtCacheDir(app)
                                        } else {
                                            null
                                        },
                                        moeStreaming = resolved.moeStreaming,
                                        isMoe = isMoe,
                                        moeCacheMib = resolved.moeCacheMib,
                                        cacheReuse = 256,
                                        cacheRamMib = 1024,
                                        thinkingMode = resolved.thinkingMode,
                                        speculativeDecoding = resolved.speculativeDecoding,
                                        maxNumTokens = if (c.engine == EngineKind.LITERT_LM) {
                                            ContextPolicy.clampLiteRtMaxTokens(resolved.contextSize)
                                        } else {
                                            null
                                        },
                                    ),
                                )
                            },
                            runtimeSettings = runtimeSettings,
                            onUpdateRuntimeSettings = ::updateRuntimeSettings,
                            unloading = unloading,
                            onUnload = { unloadActive() },
                            onDelete = { pendingDelete = it },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }

                if (filter == "all" && readyEntries.isNotEmpty()) {
                    item { Spacer(Modifier.height(4.dp)) }
                    item {
                        ReadyHeader(
                            count = readyEntries.size,
                            scanning = scanningExternal,
                            canScan = hasStorageAccess,
                            onRescan = { scanExternalModels(announce = true) },
                        )
                    }
                    items(readyEntries.size, key = { "ready-all:${readyEntries[it].id}" }) { index ->
                        val entry = readyEntries[index]
                        ImportedModelCard(
                            entry = entry,
                            status = status,
                            catalog = catalogPool,
                            runtimeSettings = runtimeSettings,
                            availableRamBytes = availableRamBytes,
                            availableStorageBytes = availableStorageBytes,
                            totalRamBytes = totalRamBytes,
                            runtimeCaps = runtimeCaps,
                            onUpdateRuntimeSettings = ::updateRuntimeSettings,
                            unloading = unloading,
                            onLoad = { loadReadyEntry(entry) },
                            onUnload = { unloadActive() },
                            onDelete = { pendingDelete = entry },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }
            }
            item { Spacer(Modifier.height(10.dp)) }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = Palette.CardElevated,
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
private fun Modifier.localCard(active: Boolean = false): Modifier {
    val shape = RoundedCornerShape(14.dp)
    val border = if (active) Palette.CardActiveBorder else Palette.CardBorder
    return this
        .fillMaxWidth()
        .clip(shape)
        .background(Palette.CardElevated)
        .border(1.dp, border, shape)
}

@Composable
private fun CompactIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(shape)
            .background(Palette.Field)
            .border(1.dp, Palette.BorderSoft, shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) Palette.Accent else Palette.TextFaint.copy(alpha = 0.55f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun SlimCheck(
    checked: Boolean,
    label: String,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (checked) Palette.AccentSoft else Palette.Field)
            .border(
                1.dp,
                if (checked) Palette.Accent.copy(alpha = 0.55f) else Palette.BorderSoft,
                shape,
            )
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(13.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (checked && enabled) Palette.Accent else Palette.TextFaint.copy(alpha = 0.18f))
                .border(
                    1.dp,
                    if (checked && enabled) Palette.Accent else Palette.Border,
                    RoundedCornerShape(4.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (checked && enabled) {
                Icon(TermFoldIcons.Check, null, tint = Palette.OnAccent, modifier = Modifier.size(10.dp))
            }
        }
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = if (enabled) Palette.Text else Palette.TextFaint,
            maxLines = 1,
        )
    }
}

@Composable
private fun DropdownPill(
    fieldLabel: String,
    selected: String,
    options: List<String>,
    enabled: Boolean = true,
    optionText: (String) -> String = { it },
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Box {
        Row(
            modifier = Modifier
                .clip(shape)
                .background(if (open) Palette.AccentSoft else Palette.Field)
                .border(
                    1.dp,
                    if (open) Palette.Accent.copy(alpha = 0.55f) else Palette.BorderSoft,
                    shape,
                )
                .clickable(enabled = enabled && options.isNotEmpty()) { open = true }
                .padding(start = 7.dp, end = 5.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$fieldLabel:",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                color = Palette.TextFaint,
                maxLines = 1,
            )
            Spacer(Modifier.width(3.dp))
            Text(
                text = selected,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                color = if (enabled) Palette.Text else Palette.TextFaint,
                maxLines = 1,
            )
            Spacer(Modifier.width(1.dp))
            Icon(
                TermFoldIcons.ChevronDown,
                contentDescription = null,
                tint = Palette.TextFaint,
                modifier = Modifier.size(13.dp),
            )
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = Palette.CardElevated,
            shape = shape,
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = optionText(option),
                            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                            color = if (option == selected) Palette.Accent else Palette.Text,
                            maxLines = 1,
                        )
                    },
                    onClick = {
                        open = false
                        onSelect(option)
                    },
                    modifier = Modifier.height(34.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                )
            }
        }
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

/** Friendly error banner with a collapsible Details / Copy log dialog for the sanitized log. */
@Composable
private fun ErrorNoticeLine(
    error: LocalLlmError,
    showSummary: Boolean = true,
) {
    var showDetails by remember(error) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Palette.Card)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        if (showSummary) {
            Text(
                text = error.summary,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Pink,
            )
        }
        if (error.reason.isNotBlank() && !error.reason.equals(error.summary, ignoreCase = true)) {
            if (showSummary) Spacer(Modifier.height(2.dp))
            Text(
                text = error.reason,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Pink,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.local_models_error_details_action),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = Palette.Accent,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { showDetails = true }
                .padding(vertical = 2.dp, horizontal = 2.dp),
        )
    }
    if (showDetails) {
        ErrorDetailsDialog(error = error, onDismiss = { showDetails = false })
    }
}

@Composable
private fun ErrorDetailsDialog(
    error: LocalLlmError,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    var copied by remember(error) { mutableStateOf(false) }
    val logText = remember(error) { error.logText() }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.CardElevated,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = stringResource(R.string.local_models_error_details_title),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Text,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = logText,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = Mono,
                        fontSize = 10.sp,
                        lineHeight = 15.sp,
                    ),
                    color = Palette.TextDim,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                clipboard?.setPrimaryClip(ClipData.newPlainText("AKN Foundry error log", logText))
                copied = true
            }) {
                Text(
                    text = stringResource(
                        if (copied) R.string.local_models_error_copied else R.string.local_models_error_copy_log,
                    ),
                    color = Palette.Accent,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.local_models_error_close), color = Palette.TextDim)
            }
        },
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
    serverError: LocalLlmError?,
    actionError: LocalLlmError? = null,
    onUnload: () -> Unit,
    onReload: () -> Unit,
    unloading: Boolean = false,
    canReload: Boolean,
    onToggleServerSettings: () -> Unit,
    onPortChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onSaveServer: () -> Unit,
) {
    val crashStopped = LocalModelStatusIndicator.isCrashStopped(status)
    val phaseColour = when (status.phase) {
        "loaded", "running" -> Palette.Green
        "loading", "unloading" -> Palette.Yellow
        "error" -> Palette.Pink
        "stopped" -> if (crashStopped) Palette.Pink else Palette.TextFaint
        else -> Palette.TextFaint
    }
    val phaseLabel = when {
        status.phase == "loaded" -> stringResource(R.string.local_models_phase_loaded)
        status.phase == "running" -> stringResource(R.string.local_models_phase_running)
        status.phase == "loading" -> stringResource(R.string.local_models_phase_loading)
        status.phase == "unloading" -> stringResource(R.string.local_models_phase_unloading)
        status.phase == "error" -> stringResource(R.string.local_models_phase_error)
        crashStopped -> stringResource(R.string.local_models_phase_stopped)
        else -> stringResource(R.string.local_models_phase_unloaded)
    }
    val busy = status.phase == "loading" || status.phase == "unloading"
    val modelError = status.errorReport() ?: actionError
    var showBackendDetails by remember(status.modelId) { mutableStateOf(false) }
    val hasBackendDetails = !status.systemInfo.isNullOrBlank() ||
        !status.backendReason.isNullOrBlank() ||
        !status.backendNote.isNullOrBlank() ||
        !status.mmprojStatus.isNullOrBlank() ||
        !status.openClCache.isNullOrBlank() ||
        !status.generationError.isNullOrBlank() ||
        !status.generationErrorDetails.isNullOrBlank()
    // One crisp line only; verbose reason/note/system info live in BackendDetailsDialog.
    val backendLine = status.activeModelBackendLine(hasBackendDetails)
    val rssText = stringResource(
        R.string.local_models_telemetry_rss,
        PreflightGuard.formatRssLabel(status.rssMb),
    )
    val prefillText = if (status.prefillTokensPerSec > 0.0) {
        stringResource(
            R.string.local_models_telemetry_prefill,
            String.format(Locale.US, "%.1f", status.prefillTokensPerSec),
        )
    } else {
        null
    }
    val decodeRate = if (status.decodeTokensPerSec > 0.0) {
        status.decodeTokensPerSec
    } else {
        status.tokensPerSec
    }
    val decodeText = if (decodeRate > 0.0) {
        stringResource(
            R.string.local_models_telemetry_decode,
            String.format(Locale.US, "%.1f", decodeRate),
        )
    } else {
        null
    }
    val telemetryText = listOfNotNull(
        if (status.contextSize > 0) "ctx ${status.contextSize}" else null,
        if (backendLine.contains("RSS ")) null else rssText,
        prefillText,
        decodeText,
        if (status.moeStreaming) stringResource(R.string.local_models_telemetry_moe) else null,
    ).joinToString(" · ")

    Column(
        modifier = Modifier
            .localCard(active = status.isLoaded)
            .padding(horizontal = 13.dp, vertical = 10.dp),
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
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = phaseLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = phaseColour,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        if (status.isLoaded || busy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = status.modelName ?: status.modelId ?: stringResource(R.string.local_models_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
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
            Spacer(Modifier.height(2.dp))
            Text(
                text = backendLine,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = Palette.Accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (telemetryText.isNotBlank()) {
                Spacer(Modifier.height(1.dp))
                Text(
                    text = telemetryText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                BigActionButton(
                    label = stringResource(R.string.local_models_unload),
                    enabled = true,
                    primary = true,
                    height = 32.dp,
                    onClick = onUnload,
                )
                if (status.phase == "error" || status.phase == "stopped") {
                    BigActionButton(
                        label = stringResource(R.string.local_models_load),
                        enabled = canReload,
                        primary = false,
                        height = 32.dp,
                        onClick = onReload,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (busy) {
                    CircularProgressIndicator(
                        Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = Palette.Yellow,
                    )
                }
            }
            modelError?.let {
                Spacer(Modifier.height(6.dp))
                ErrorNoticeLine(it)
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val failed = status.phase == "error" || crashStopped || modelError != null
                val reloadable = status.phase == "error" || status.phase == "stopped"
                Text(
                    text = modelError?.summary ?: stringResource(R.string.local_models_no_model_loaded),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = if (failed) Palette.Pink else Palette.TextDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (unloading) {
                    BigActionButton(
                        label = stringResource(R.string.local_models_unloading_action),
                        enabled = false,
                        primary = false,
                        height = 30.dp,
                        onClick = {},
                    )
                } else if (reloadable) {
                    BigActionButton(
                        label = stringResource(R.string.local_models_load),
                        enabled = canReload,
                        primary = false,
                        height = 30.dp,
                        onClick = onReload,
                    )
                }
            }
            modelError?.let {
                Spacer(Modifier.height(5.dp))
                ErrorNoticeLine(it, showSummary = false)
            }
        }

        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "${stringResource(R.string.local_models_endpoint)} · ${serverConfig.endpoint} · " +
                    (if (serverConfig.token.isBlank()) {
                        stringResource(R.string.local_models_token_none)
                    } else {
                        stringResource(R.string.local_models_token_set)
                    }),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 9.sp),
                color = Palette.TextDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (hasBackendDetails) {
                Spacer(Modifier.width(6.dp))
                PillButton(
                    label = stringResource(R.string.local_models_details),
                    onClick = { showBackendDetails = true },
                )
            }
            Spacer(Modifier.width(6.dp))
            PillButton(
                label = stringResource(
                    if (showServerSettings) R.string.local_models_hide_server_settings
                    else R.string.local_models_server_settings,
                ),
                onClick = onToggleServerSettings,
            )
        }
        if (showServerSettings) {
            Spacer(Modifier.height(8.dp))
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
                        Spacer(Modifier.height(3.dp))
                        ErrorNoticeLine(it)
                    }
                }
            }
        }
    }
    if (showBackendDetails) {
        BackendDetailsDialog(status = status, onDismiss = { showBackendDetails = false })
    }
}

@Composable
private fun BackendDetailsDialog(
    status: EngineStatus,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val reason = status.resolvedBackendReason()?.takeIf { it.isNotBlank() }
    var copied by remember(
        reason,
        status.systemInfo,
        status.mmprojStatus,
        status.openClCache,
        status.generationError,
        status.generationErrorDetails,
        status.openAiDiagnostics,
    ) {
        mutableStateOf(false)
    }
    val detailText = remember(
        status.backend,
        reason,
        status.backendNote,
        status.systemInfo,
        status.mmprojStatus,
        status.openClCache,
        status.generationError,
        status.generationErrorDetails,
        status.openAiDiagnostics,
    ) {
        buildString {
            append("Backend: ").append(
                status.backend?.takeIf { it.isNotBlank() }?.let {
                    if (it.equals("CPU", ignoreCase = true)) "CPU (SIMD)" else it
                } ?: "CPU (SIMD)",
            )
            reason?.let {
                append("\nBackend reason:\n").append(it)
            }
            status.backendNote?.takeIf { it.isNotBlank() }?.let {
                append("\nBackend note:\n").append(it)
            }
            status.mmprojStatus?.takeIf { it.isNotBlank() }?.let {
                append("\nmmproj:\n").append(it)
            }
            status.openClCache?.takeIf { it.isNotBlank() }?.let {
                append("\nOpenCL cache:\n").append(it)
            }
            status.systemInfo?.takeIf { it.isNotBlank() }?.let {
                append("\nSystem info:\n").append(it)
            }
            status.generationError?.takeIf { it.isNotBlank() }?.let {
                append("\nLast generation error:\n").append(it)
            }
            status.generationErrorDetails?.takeIf { it.isNotBlank() }?.let {
                append("\nGeneration details:\n").append(it)
            }
            if (status.openAiDiagnostics.isNotEmpty()) {
                append("\nOpenCode / OpenAI request diagnostics (last ")
                append(status.openAiDiagnostics.size).append("):\n")
                status.openAiDiagnostics.forEachIndexed { index, entry ->
                    append("--- Turn ").append(index + 1).append(" ---\n")
                    append(entry.format()).append('\n')
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.CardElevated,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = stringResource(R.string.local_models_details_title),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Text,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = detailText,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = Mono,
                        fontSize = 10.sp,
                        lineHeight = 15.sp,
                    ),
                    color = Palette.TextDim,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                clipboard?.setPrimaryClip(ClipData.newPlainText("AKN Foundry backend diagnostics", detailText))
                copied = true
            }) {
                Text(
                    text = stringResource(
                        if (copied) R.string.local_models_error_copied else R.string.local_models_error_copy_log,
                    ),
                    color = Palette.Accent,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.local_models_error_close), color = Palette.TextDim)
            }
        },
    )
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
private fun StorageAccessCard(
    hasAccess: Boolean,
    scanning: Boolean,
    onGrant: () -> Unit,
) {
    Column(
        modifier = Modifier
            .localCard()
            .padding(horizontal = 13.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TermFoldIcons.FolderImport, null, tint = Palette.Accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = stringResource(R.string.local_models_storage_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (scanning) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Palette.Accent)
            }
        }
        if (!hasAccess) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.local_models_storage_body),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = Palette.TextDim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(7.dp))
            BigActionButton(
                label = stringResource(R.string.local_models_storage_grant),
                enabled = true,
                primary = true,
                height = 34.dp,
                modifier = Modifier.fillMaxWidth(),
                onClick = onGrant,
            )
        } else if (scanning) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = stringResource(R.string.local_models_storage_scanning),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = Palette.TextDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ReadyHeader(
    count: Int,
    scanning: Boolean,
    canScan: Boolean,
    onRescan: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "${stringResource(R.string.local_models_imported_section)} · $count",
            style = MaterialTheme.typography.labelLarge,
            color = Palette.TextDim,
            modifier = Modifier.weight(1f),
        )
        if (scanning) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Palette.Accent)
        } else if (canScan) {
            PillButton(
                label = stringResource(R.string.local_models_storage_rescan),
                onClick = onRescan,
            )
        }
    }
}

@Composable
private fun ImportModelCard(
    importBusy: Boolean,
    importProgress: Float?,
    hasStorageAccess: Boolean,
    scanningExternal: Boolean,
    onImportFile: () -> Unit,
    onImportFolder: () -> Unit,
    onRescan: () -> Unit,
) {
    Column(
        modifier = Modifier
            .localCard(active = importBusy || scanningExternal)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TermFoldIcons.FolderImport, null, tint = Palette.Accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = stringResource(R.string.local_models_import_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(4.dp))
            CompactIconButton(
                icon = TermFoldIcons.FilePlus,
                contentDescription = stringResource(R.string.local_models_import_file),
                enabled = !importBusy,
                onClick = onImportFile,
            )
            Spacer(Modifier.width(4.dp))
            CompactIconButton(
                icon = TermFoldIcons.FolderPlus,
                contentDescription = stringResource(R.string.local_models_import_folder),
                enabled = !importBusy,
                onClick = onImportFolder,
            )
            Spacer(Modifier.width(4.dp))
            if (scanningExternal) {
                Box(
                    modifier = Modifier.size(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Palette.Accent)
                }
            } else {
                CompactIconButton(
                    icon = TermFoldIcons.Refresh,
                    contentDescription = stringResource(R.string.local_models_storage_rescan),
                    enabled = hasStorageAccess && !importBusy,
                    onClick = onRescan,
                )
            }
        }
        val secondaryLine: Pair<String, Color>? = when {
            importBusy -> stringResource(
                R.string.local_models_importing,
                (((importProgress ?: 0f) * 100).roundToInt()).coerceIn(0, 100),
            ) to Palette.Accent
            scanningExternal -> stringResource(R.string.local_models_storage_scanning) to Palette.TextDim
            !hasStorageAccess -> stringResource(R.string.local_models_storage_required_for_external) to Palette.Yellow
            else -> null
        }
        secondaryLine?.let { (line, colour) ->
            Spacer(Modifier.height(3.dp))
            Text(
                text = line,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = colour,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RuntimeTunePanel(
    engine: EngineKind,
    runtimeCaps: LlamaRuntimeCapabilities,
    resolved: ResolvedModelRuntimeSettings,
    supportsThinking: Boolean,
    isMoe: Boolean,
    streamingEligible: Boolean,
    npuSupported: Boolean,
    onHardwareMode: (BackendPreference) -> Unit,
    onThinkingMode: (Boolean) -> Unit,
    onPrecision: (String) -> Unit,
    onMoeStreaming: (Boolean) -> Unit,
    onNCpuMoe: (Int) -> Unit,
    onMoeCacheMib: (Int) -> Unit,
    onContextSize: (Int) -> Unit,
    maxContext: Int = ModelRuntimeSettings.MAX_CONTEXT,
    onSpeculativeDecoding: (Boolean) -> Unit = {},
    mmprojAvailable: Boolean = false,
    onIncludeVision: (Boolean) -> Unit = {},
) {
    val backend = resolved.hardwareMode
    val thinkingMode = resolved.thinkingMode
    val panelShape = RoundedCornerShape(11.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(panelShape)
            .background(Palette.Field.copy(alpha = 0.55f))
            .border(1.dp, Palette.BorderSoft, panelShape)
            .padding(horizontal = 9.dp, vertical = 8.dp),
    ) {
        Text(
            text = stringResource(R.string.local_models_hardware),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.6.sp),
            color = Palette.TextFaint,
        )
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChoicePill(
                label = stringResource(R.string.local_models_backend_auto),
                selected = backend == BackendPreference.AUTO,
                onClick = { onHardwareMode(BackendPreference.AUTO) },
            )
            ChoicePill(
                label = stringResource(R.string.local_models_backend_cpu),
                selected = backend == BackendPreference.CPU,
                onClick = { onHardwareMode(BackendPreference.CPU) },
            )
            ChoicePill(
                label = stringResource(R.string.local_models_backend_gpu),
                selected = backend == BackendPreference.GPU,
                onClick = { onHardwareMode(BackendPreference.GPU) },
            )
            if (engine == EngineKind.LLAMA_CPP) {
                ChoicePill(
                    label = stringResource(R.string.local_models_backend_hybrid),
                    selected = backend == BackendPreference.HYBRID,
                    onClick = { onHardwareMode(BackendPreference.HYBRID) },
                )
            }
            ChoicePill(
                label = stringResource(R.string.local_models_backend_npu),
                selected = backend == BackendPreference.NPU,
                enabled = npuSupported,
                onClick = { onHardwareMode(BackendPreference.NPU) },
            )
        }
        val hardwareNote = when {
            backend == BackendPreference.NPU -> runtimeCaps.npuNote.ifBlank {
                stringResource(R.string.local_models_litert_gpu_note)
            }
            engine == EngineKind.LITERT_LM && backend == BackendPreference.GPU -> {
                if (runtimeCaps.openClAvailable) {
                    stringResource(R.string.local_models_litert_gpu_note)
                } else {
                    stringResource(R.string.local_models_litert_gpu_note) + " · " + runtimeCaps.openClNote
                }
            }
            engine == EngineKind.LITERT_LM -> stringResource(R.string.local_models_litert_cpu_note)
            engine == EngineKind.MNN && (backend == BackendPreference.GPU || backend == BackendPreference.HYBRID) -> {
                if (runtimeCaps.openClAvailable) {
                    stringResource(R.string.local_models_mnn_gpu_note)
                } else {
                    stringResource(R.string.local_models_mnn_gpu_note) + " · " + runtimeCaps.openClNote
                }
            }
            engine == EngineKind.MNN && backend == BackendPreference.AUTO ->
                stringResource(R.string.local_models_auto_note)
            engine == EngineKind.MNN -> stringResource(R.string.local_models_mnn_cpu_note)
            backend == BackendPreference.HYBRID -> {
                if (runtimeCaps.openClAvailable) {
                    stringResource(R.string.local_models_hybrid_note)
                } else {
                    stringResource(R.string.local_models_hybrid_note) + " · " + runtimeCaps.openClNote
                }
            }
            backend == BackendPreference.GPU -> {
                if (runtimeCaps.openClAvailable) {
                    stringResource(R.string.local_models_gpu_note)
                } else {
                    runtimeCaps.openClNote.ifBlank {
                        stringResource(R.string.local_models_opencl_unavailable)
                    }
                }
            }
            backend == BackendPreference.AUTO -> {
                if (runtimeCaps.openClAvailable) {
                    stringResource(R.string.local_models_gpu_note)
                } else {
                    runtimeCaps.openClNote.ifBlank {
                        stringResource(R.string.local_models_opencl_unavailable)
                    }
                }
            }
            else -> stringResource(R.string.local_models_cpu_note)
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = hardwareNote,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = Palette.TextFaint,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        if (engine == EngineKind.LLAMA_CPP && mmprojAvailable) {
            Spacer(Modifier.height(7.dp))
            CheckRow(
                checked = resolved.includeVision,
                label = stringResource(R.string.local_models_load_mmproj),
                onChange = onIncludeVision,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.local_models_mmproj_hint),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                color = Palette.TextFaint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val speculativeEligible = engine == EngineKind.LITERT_LM &&
            backend != BackendPreference.CPU &&
            backend != BackendPreference.NPU
        if (speculativeEligible) {
            Spacer(Modifier.height(7.dp))
            CheckRow(
                checked = resolved.speculativeDecoding,
                label = stringResource(R.string.local_models_speculative_decoding),
                onChange = onSpeculativeDecoding,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.local_models_speculative_hint),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                color = Palette.TextFaint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (supportsThinking) {
            Spacer(Modifier.height(7.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onThinkingMode(!thinkingMode) }
                    .padding(vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.local_models_thinking_mode),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        color = Palette.Text,
                        maxLines = 1,
                    )
                    Text(
                        text = stringResource(
                            if (thinkingMode) R.string.local_models_thinking_on
                            else R.string.local_models_thinking_off,
                        ),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = Palette.TextFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = thinkingMode,
                    onCheckedChange = onThinkingMode,
                    modifier = Modifier.scale(0.8f),
                )
            }
        }

        if (engine == EngineKind.MNN) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.local_models_mnn_precision),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.6.sp),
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
                        selected = resolved.precision == value,
                        onClick = { onPrecision(value) },
                    )
                }
            }
        }

        // Sparse MoE controls ONLY for genuine MoE models.
        if (isMoe && engine == EngineKind.LLAMA_CPP) {
            Spacer(Modifier.height(8.dp))
            CheckRow(
                checked = resolved.moeStreaming,
                enabled = streamingEligible,
                label = stringResource(R.string.local_models_moe_streaming),
                onChange = onMoeStreaming,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (streamingEligible) {
                    stringResource(R.string.local_models_moe_streaming_hint)
                } else {
                    stringResource(R.string.local_models_moe_streaming_unavailable)
                },
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = if (streamingEligible) Palette.Yellow else Palette.TextFaint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.local_models_moe_cpu_layers),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.TextFaint,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf(0, 16, 32).forEach { layers ->
                        ChoicePill(
                            label = if (layers == 0) {
                                stringResource(R.string.local_models_moe_cpu_layers_off)
                            } else {
                                layers.toString()
                            },
                            selected = resolved.nCpuMoe == layers,
                            onClick = { onNCpuMoe(layers) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.local_models_moe_cache),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.TextFaint,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.local_models_moe_cache_value, resolved.moeCacheMib),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.Accent,
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                listOf(256, 512, 1024).forEach { mib ->
                    ChoicePill(
                        label = stringResource(R.string.local_models_moe_cache_value, mib),
                        selected = resolved.moeCacheMib == mib,
                        onClick = { onMoeCacheMib(mib) },
                    )
                }
            }
        }

        Spacer(Modifier.height(9.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.local_models_context),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.6.sp),
                color = Palette.TextFaint,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.local_models_ctx_value, resolved.contextSize),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = Palette.Accent,
            )
        }
        val minContext = 2048
        val sliderMax = maxContext.coerceAtLeast(minContext)
        val sliderSteps = (((sliderMax - minContext) / 512f).roundToInt() - 1).coerceAtLeast(0)
        Slider(
            value = resolved.contextSize.toFloat().coerceIn(minContext.toFloat(), sliderMax.toFloat()),
            onValueChange = { raw ->
                onContextSize(
                    ((raw / 512f).roundToInt() * 512).coerceIn(minContext, sliderMax),
                )
            },
            valueRange = minContext.toFloat()..sliderMax.toFloat(),
            steps = sliderSteps,
            modifier = Modifier.fillMaxWidth().height(30.dp),
            colors = SliderDefaults.colors(
                thumbColor = Palette.Accent,
                activeTrackColor = Palette.Accent,
                inactiveTrackColor = Palette.Field,
                activeTickColor = Palette.OnAccent,
                inactiveTickColor = Palette.TextFaint,
            ),
        )
        if (engine == EngineKind.LITERT_LM &&
            resolved.includeVision &&
            resolved.contextSize >= ContextPolicy.LITERT_MANUAL_MAX_TOKENS
        ) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = stringResource(R.string.local_models_ctx_vision_warning),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = Palette.Yellow,
            )
        }
    }
}

private fun contextShortLabel(contextSize: Int): String =
    if (contextSize % 1024 == 0) {
        "${contextSize / 1024}k"
    } else {
        String.format(Locale.US, "%.1fk", contextSize / 1024.0)
    }

private fun backendShortLabelRes(backend: BackendPreference): Int = when (backend) {
    BackendPreference.AUTO -> R.string.local_models_backend_short_auto
    BackendPreference.CPU -> R.string.local_models_backend_short_cpu
    BackendPreference.GPU -> R.string.local_models_backend_short_gpu
    BackendPreference.HYBRID -> R.string.local_models_backend_short_hybrid
    BackendPreference.NPU -> R.string.local_models_backend_short_npu
}

@Composable
private fun ImportedModelCard(
    entry: LocalModelEntry,
    status: EngineStatus,
    catalog: List<LocalModelCatalogEntry>,
    runtimeSettings: Map<String, ModelRuntimeSettings>,
    availableRamBytes: Long,
    availableStorageBytes: Long,
    totalRamBytes: Long,
    runtimeCaps: LlamaRuntimeCapabilities,
    onUpdateRuntimeSettings: (String, (ModelRuntimeSettings) -> ModelRuntimeSettings) -> Unit,
    unloading: Boolean = false,
    onLoad: () -> Unit,
    onUnload: () -> Unit,
    onDelete: () -> Unit,
) {
    val loaded = status.isLoaded && status.modelId == entry.id
    val loading = status.phase == "loading" && status.modelId == entry.id
    val hasMmproj = !entry.mmprojPath.isNullOrBlank()
    val meta = listOfNotNull(
        entry.family.takeIf { it.isNotBlank() },
        entry.variantLabel.takeIf { it.isNotBlank() }
            ?: entry.quant.takeIf { it.isNotBlank() && !it.equals("default", ignoreCase = true) },
    ).joinToString(" · ")

    val profile = EntryRuntimeProfiles.profile(
        entry = entry,
        catalog = catalog,
        totalRamBytes = totalRamBytes,
        availableStorageBytes = availableStorageBytes,
        npuAvailable = runtimeCaps.npuAvailable,
    )
    val resolved = EntryRuntimeProfiles.resolve(profile, runtimeSettings[profile.key])
    val effectiveIncludeVision = resolved.includeVision && profile.visionAvailable
    val modelBytes = entry.sizeBytes
    val preflight = PreflightGuard.check(
        PreflightRequest(
            modelBytes = modelBytes,
            contextSize = resolved.contextSize,
            availableRamBytes = availableRamBytes,
            availableStorageBytes = availableStorageBytes,
            kvBytesPerToken = PreflightGuard.defaultKvBytesPerToken(entry.engine),
            totalRamBytes = totalRamBytes,
            moeStreaming = resolved.moeStreaming,
        ),
    )
    val steppedContext = PreflightGuard.reduceTo4kContext(resolved.contextSize) ?: if (preflight.needsLowRamConfirmation) {
        PreflightGuard.stepDownContext(
            currentContext = resolved.contextSize,
            modelBytes = modelBytes,
            availableRamBytes = availableRamBytes,
            totalRamBytes = totalRamBytes,
            engine = entry.engine,
            moeStreaming = resolved.moeStreaming,
        )
    } else {
        null
    }

    fun updateSettings(transform: (ModelRuntimeSettings) -> ModelRuntimeSettings) {
        onUpdateRuntimeSettings(profile.key, transform)
    }

    var tuneExpanded by rememberSaveable(profile.key) { mutableStateOf(false) }
    val backendShort = stringResource(backendShortLabelRes(resolved.hardwareMode))
    val contextShort = contextShortLabel(resolved.contextSize)

    val statusText: String
    val statusColor: Color
    when {
        loading -> {
            statusText = stringResource(R.string.local_models_phase_loading)
            statusColor = Palette.TextDim
        }
        unloading -> {
            statusText = stringResource(R.string.local_models_unloading_action)
            statusColor = Palette.TextDim
        }
        loaded -> {
            val liveBackend = status.backend?.takeIf { it.isNotBlank() } ?: "CPU"
            val rssText = stringResource(
                R.string.local_models_telemetry_rss,
                PreflightGuard.formatRssLabel(status.rssMb),
            )
            statusText = listOfNotNull(
                liveBackend,
                if (status.contextSize > 0) "ctx ${status.contextSize}" else null,
                rssText,
                if (status.moeStreaming) stringResource(R.string.local_models_moe_streaming) else null,
            ).joinToString(" · ")
            statusColor = Palette.Accent
        }
        !preflight.canLoad -> {
            statusText = preflight.blockReason ?: stringResource(R.string.local_models_no_quant_fits)
            statusColor = Palette.Pink
        }
        preflight.warning != null -> {
            statusText = preflight.warning
            statusColor = Palette.Yellow
        }
        else -> {
            statusText = stringResource(R.string.local_models_status_ready)
            statusColor = Palette.Green
        }
    }

    Column(
        modifier = Modifier
            .localCard(active = loaded)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            EngineBadge(entry.engine.apiLabel)
            if (hasMmproj && entry.engine != EngineKind.LITERT_LM) {
                Spacer(Modifier.width(4.dp))
                TagPill(stringResource(R.string.local_models_ready_mmproj), Palette.Green)
            } else if (entry.supportsVision) {
                Spacer(Modifier.width(4.dp))
                TagPill(stringResource(R.string.local_models_cap_vision), Palette.Green)
            }
        }
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(5.dp))
            } else {
                Spacer(Modifier.weight(1f))
            }
            TagPill(
                text = PreflightGuard.formatBytes(entry.sizeBytes),
                colour = Palette.TextDim,
            )
            if (loaded) {
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.local_models_loaded),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.Green,
                )
            }
        }
        if (profile.visionAvailable && entry.engine == EngineKind.LITERT_LM) {
            Spacer(Modifier.height(5.dp))
            SlimCheck(
                checked = effectiveIncludeVision,
                label = stringResource(R.string.local_models_card_vision_builtin),
                onChange = { checked ->
                    updateSettings { it.withIncludeVision(checked) }
                },
            )
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
            color = statusColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (steppedContext != null && !loaded && !loading) {
            Spacer(Modifier.height(4.dp))
            ChoicePill(
                label = stringResource(
                    R.string.local_models_reduce_context,
                    contextShortLabel(steppedContext),
                ),
                selected = false,
                onClick = { updateSettings { it.withContextSize(steppedContext) } },
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (entry.exists()) {
                when {
                    unloading -> BigActionButton(
                        label = stringResource(R.string.local_models_unloading_action),
                        enabled = false,
                        primary = true,
                        height = 32.dp,
                        onClick = {},
                    )
                    loaded -> BigActionButton(
                        label = stringResource(R.string.local_models_unload),
                        enabled = true,
                        primary = true,
                        height = 32.dp,
                        onClick = onUnload,
                    )
                    loading -> BigActionButton(
                        label = stringResource(R.string.local_models_phase_loading),
                        enabled = false,
                        primary = true,
                        height = 32.dp,
                        onClick = {},
                    )
                    else -> BigActionButton(
                        label = if (preflight.needsLowRamConfirmation) {
                            stringResource(R.string.local_models_load_anyway)
                        } else {
                            stringResource(R.string.local_models_load)
                        },
                        enabled = preflight.canLoad,
                        primary = true,
                        height = 32.dp,
                        onClick = onLoad,
                    )
                }
            }
            val tuneShape = RoundedCornerShape(9.dp)
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .clip(tuneShape)
                    .background(if (tuneExpanded) Palette.AccentSoft else Palette.Field)
                    .border(
                        1.dp,
                        if (tuneExpanded) Palette.Accent.copy(alpha = 0.55f) else Palette.BorderSoft,
                        tuneShape,
                    )
                    .clickable { tuneExpanded = !tuneExpanded }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    TermFoldIcons.Gear,
                    contentDescription = stringResource(R.string.local_models_tune_cd),
                    tint = if (tuneExpanded) Palette.Accent else Palette.TextDim,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "$backendShort · $contextShort",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = if (tuneExpanded) Palette.Accent else Palette.Text,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.weight(1f))
            if (!loaded) {
                Text(
                    text = stringResource(R.string.local_models_delete),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.Pink,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onDelete)
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                )
            }
        }
        if (tuneExpanded) {
            Spacer(Modifier.height(8.dp))
            RuntimeTunePanel(
                engine = entry.engine,
                runtimeCaps = runtimeCaps,
                resolved = resolved,
                supportsThinking = profile.supportsThinking,
                isMoe = profile.isMoe,
                streamingEligible = profile.streamingEligible,
                npuSupported = profile.npuSupported,
                onHardwareMode = { mode -> updateSettings { it.withHardwareMode(mode) } },
                onThinkingMode = { value -> updateSettings { it.withThinkingMode(value) } },
                onPrecision = { value -> updateSettings { it.withPrecision(value) } },
                onMoeStreaming = { value -> updateSettings { it.withMoeStreaming(value) } },
                onNCpuMoe = { value -> updateSettings { it.withNCpuMoe(value) } },
                onMoeCacheMib = { value -> updateSettings { it.withMoeCacheMib(value) } },
                onContextSize = { value -> updateSettings { it.withContextSize(value) } },
                maxContext = profile.maxContext,
                onSpeculativeDecoding = { value -> updateSettings { it.withSpeculativeDecoding(value) } },
                mmprojAvailable = profile.visionAvailable,
                onIncludeVision = { value -> updateSettings { it.withIncludeVision(value) } },
            )
        }
    }
}

@Composable
private fun FamilyModelCard(
    group: ModelFamilyGroup,
    entries: List<LocalModelEntry>,
    status: EngineStatus,
    availableRamBytes: Long,
    availableStorageBytes: Long,
    totalRamBytes: Long,
    runtimeCaps: LlamaRuntimeCapabilities,
    runtimeSettings: Map<String, ModelRuntimeSettings>,
    onUpdateRuntimeSettings: (String, (ModelRuntimeSettings) -> ModelRuntimeSettings) -> Unit,
    downloadProgress: (LocalModelCatalogEntry, LocalModelVariant) -> Float?,
    downloadError: (LocalModelCatalogEntry, LocalModelVariant) -> LocalLlmError?,
    onDownload: (LocalModelCatalogEntry, LocalModelVariant, Boolean) -> Unit,
    onLoad: (LocalModelEntry, LocalModelCatalogEntry, ResolvedModelRuntimeSettings, Boolean, Boolean) -> Unit,
    unloading: Boolean = false,
    onUnload: () -> Unit,
    onDelete: (LocalModelEntry) -> Unit,
) {
    val sizeLabels = group.sizeOptions.map { it.label }.ifEmpty { listOf("Standard") }
    var sizeLabelState by rememberSaveable(group.key) { mutableStateOf(sizeLabels.first()) }
    val currentSize = sizeLabelState.takeIf { it in sizeLabels } ?: sizeLabels.first()
    val sizedCards = remember(group, currentSize) {
        ModelFamilyGrouping.cardsFor(group, currentSize, null)
    }
    val flavorLabels = remember(sizedCards) {
        sizedCards.map { ModelFamilyGrouping.flavorLabel(it) }.distinct().ifEmpty { listOf("Standard") }
    }
    var flavorLabelState by rememberSaveable(group.key) { mutableStateOf(flavorLabels.first()) }
    val currentFlavor = flavorLabelState.takeIf { it in flavorLabels } ?: flavorLabels.first()
    val card = remember(sizedCards, currentFlavor) {
        sizedCards.firstOrNull { ModelFamilyGrouping.flavorLabel(it) == currentFlavor }
            ?: sizedCards.firstOrNull()
            ?: group.cards.first()
    }

    var variantId by rememberSaveable(group.key) { mutableStateOf("") }
    var tuneExpanded by rememberSaveable(group.key) { mutableStateOf(false) }
    val supportsThinking = remember(card.id, card.name, card.family, group.family, group.key) {
        OpenAiProtocol.supportsThinkingMode(card.id, card.name, card.family, group.family, group.key)
    }
    val defaultBackend = when (card.engine) {
        EngineKind.LITERT_LM -> card.defaultBackend
        EngineKind.LLAMA_CPP, EngineKind.MNN -> BackendPreference.AUTO
    }
    val npuSupported = card.engine == EngineKind.LITERT_LM && runtimeCaps.npuAvailable
    val defaultIncludeVision = false
    val visionPossibleForCard = card.supportsVision &&
        (card.engine == EngineKind.LITERT_LM || card.variants.any { it.mmprojFile != null })

    fun storedFor(v: LocalModelVariant?): ModelRuntimeSettings? =
        v?.let { runtimeSettings[RuntimeSettingsKeys.forCatalog(card, it)] }

    fun visionChoiceFor(v: LocalModelVariant?): Boolean {
        val base = storedFor(v)?.includeVision ?: defaultIncludeVision
        val available = card.supportsVision &&
            (card.engine == EngineKind.LITERT_LM || v?.mmprojFile != null)
        return base && available
    }

    val defaultFitting = remember(
        card.id,
        totalRamBytes,
        availableStorageBytes,
        defaultIncludeVision,
        visionPossibleForCard,
    ) {
        ModelFamilyGrouping.fittingVariants(
            entry = card,
            totalRamBytes = totalRamBytes,
            availableStorageBytes = availableStorageBytes,
            includeMmproj = defaultIncludeVision && visionPossibleForCard,
        )
    }
    val initialVariant = card.variants.firstOrNull { it.id == variantId }
        ?: defaultFitting.firstOrNull()
        ?: card.variants.firstOrNull()
    val initialVision = visionChoiceFor(initialVariant)
    val fittingVariants = remember(
        card.id,
        totalRamBytes,
        availableStorageBytes,
        initialVision,
        visionPossibleForCard,
    ) {
        ModelFamilyGrouping.fittingVariants(
            entry = card,
            totalRamBytes = totalRamBytes,
            availableStorageBytes = availableStorageBytes,
            includeMmproj = initialVision && visionPossibleForCard,
        )
    }
    val variant = fittingVariants.firstOrNull { it.id == variantId }
        ?: fittingVariants.firstOrNull()
        ?: initialVariant
    val settingsKey = variant?.let { RuntimeSettingsKeys.forCatalog(card, it) }
    val storedSettings = variant?.let { runtimeSettings[RuntimeSettingsKeys.forCatalog(card, it)] }
    val visionAvailable = variant != null && card.supportsVision &&
        (card.engine == EngineKind.LITERT_LM || variant.mmprojFile != null)
    val preferredVision = (storedSettings?.includeVision ?: defaultIncludeVision) && visionAvailable
    val modelBytes = variant?.let {
        ModelFamilyGrouping.sizeBytes(card, it, preferredVision)
    } ?: 0L
    val isMoe = variant != null && ModelFamilyGrouping.isMoe(card, modelBytes, totalRamBytes)
    val streamingEligible = variant != null && card.engine == EngineKind.LLAMA_CPP &&
        ModelFamilyGrouping.isMoeStreamingEligible(
            entry = card,
            modelBytes = modelBytes,
            totalRamBytes = totalRamBytes,
            availableStorageBytes = availableStorageBytes,
        )
    val deviceMaxContext = if (totalRamBytes > 0L) {
        ContextPolicy.maxContextForRam(totalRamBytes)
            .coerceAtMost(card.maxContext.takeIf { it > 0 } ?: ModelRuntimeSettings.MAX_CONTEXT)
    } else {
        card.maxContext.takeIf { it > 0 } ?: ModelRuntimeSettings.MAX_CONTEXT
    }
    val resolved = RuntimeSettingsResolver.resolve(
        stored = storedSettings,
        defaultBackend = defaultBackend,
        defaultContext = card.defaultContext,
        defaultIncludeVision = defaultIncludeVision,
        engine = card.engine,
        supportsThinking = supportsThinking,
        isMoe = isMoe,
        streamingEligible = streamingEligible,
        npuSupported = npuSupported,
        maxContext = deviceMaxContext,
    )
    val effectiveIncludeVision = resolved.includeVision && visionAvailable
    val moeStreaming = resolved.moeStreaming
    val contextSize = resolved.contextSize
    val backend = resolved.hardwareMode
    val thinkingMode = resolved.thinkingMode
    val precision = resolved.precision
    val nCpuMoe = resolved.nCpuMoe
    val moeCacheMib = resolved.moeCacheMib

    fun updateSettings(transform: (ModelRuntimeSettings) -> ModelRuntimeSettings) {
        val key = settingsKey ?: return
        onUpdateRuntimeSettings(key, transform)
    }

    val estimatedRamBytes = variant?.let {
        ModelFamilyGrouping.estimatedRamBytes(
            entry = card,
            variant = it,
            includeMmproj = effectiveIncludeVision,
            contextSize = contextSize,
            totalRamBytes = totalRamBytes,
            moeStreaming = moeStreaming,
        )
    } ?: 0L
    val preflight = PreflightGuard.check(
        PreflightRequest(
            modelBytes = modelBytes,
            contextSize = contextSize,
            availableRamBytes = availableRamBytes,
            availableStorageBytes = availableStorageBytes,
            kvBytesPerToken = PreflightGuard.defaultKvBytesPerToken(card.engine),
            totalRamBytes = totalRamBytes,
            moeStreaming = moeStreaming,
        ),
    )
    val steppedContext = PreflightGuard.reduceTo4kContext(contextSize) ?: if (preflight.needsLowRamConfirmation) {
        PreflightGuard.stepDownContext(
            currentContext = contextSize,
            modelBytes = modelBytes,
            availableRamBytes = availableRamBytes,
            totalRamBytes = totalRamBytes,
            engine = card.engine,
            moeStreaming = moeStreaming,
        )
    } else {
        null
    }

    val installed = variant?.let { v ->
        entries.firstOrNull { it.curatedId == card.id && it.variantId == v.id && it.exists() }
    }
    val visionNeedsProjector = effectiveIncludeVision &&
        card.engine == EngineKind.LLAMA_CPP &&
        variant?.mmprojFile != null &&
        installed?.mmprojPath.isNullOrBlank()
    val needsVisionDownload = installed != null && visionNeedsProjector
    val progressValue = variant?.let { downloadProgress(card, it) }
    val error = variant?.let { downloadError(card, it) }
    val loaded = installed != null && status.isLoaded && status.modelId == installed.id
    val loading = installed != null && status.phase == "loading" && status.modelId == installed.id
    val downloading = progressValue != null

    val liveBackend = status.backend?.takeIf { it.isNotBlank() } ?: "CPU"
    val rssText = stringResource(
        R.string.local_models_telemetry_rss,
        PreflightGuard.formatRssLabel(status.rssMb),
    )
    val prefillText = if (status.prefillTokensPerSec > 0.0) {
        stringResource(
            R.string.local_models_telemetry_prefill,
            String.format(Locale.US, "%.1f", status.prefillTokensPerSec),
        )
    } else {
        null
    }
    val decodeRate = if (status.decodeTokensPerSec > 0.0) {
        status.decodeTokensPerSec
    } else {
        status.tokensPerSec
    }
    val decodeText = if (decodeRate > 0.0) {
        stringResource(
            R.string.local_models_telemetry_decode,
            String.format(Locale.US, "%.1f", decodeRate),
        )
    } else {
        null
    }
    val telemetryLine = listOfNotNull(
        liveBackend,
        if (status.contextSize > 0) "ctx ${status.contextSize}" else null,
        rssText,
        prefillText,
        decodeText,
        if (status.moeStreaming) stringResource(R.string.local_models_moe_streaming) else null,
    ).joinToString(" · ")

    val downloadLabel = if (needsVisionDownload) {
        stringResource(R.string.local_models_download_mmproj)
    } else {
        stringResource(R.string.local_models_download)
    }
    val statusText: String
    val statusColor: Color
    when {
        error != null -> {
            statusText = error.message
            statusColor = Palette.Pink
        }
        downloading -> {
            statusText = stringResource(
                R.string.local_models_downloading,
                (((progressValue ?: 0f) * 100).roundToInt()).coerceIn(0, 100),
            )
            statusColor = Palette.Accent
        }
        loaded -> {
            statusText = telemetryLine
            statusColor = Palette.Accent
        }
        loading -> {
            statusText = stringResource(R.string.local_models_phase_loading)
            statusColor = Palette.TextDim
        }
        variant == null -> {
            statusText = stringResource(R.string.local_models_no_quant_fits)
            statusColor = Palette.Yellow
        }
        installed == null || needsVisionDownload -> {
            when {
                !preflight.canDownload -> {
                    statusText = preflight.blockReason ?: stringResource(R.string.local_models_no_quant_fits)
                    statusColor = Palette.Pink
                }
                preflight.downloadAdvisory != null -> {
                    statusText = preflight.downloadAdvisory
                    statusColor = Palette.Yellow
                }
                else -> {
                    statusText = stringResource(R.string.local_models_status_not_downloaded)
                    statusColor = Palette.TextFaint
                }
            }
        }
        else -> {
            when {
                !preflight.canLoad && !loading -> {
                    statusText = preflight.blockReason ?: stringResource(R.string.local_models_no_quant_fits)
                    statusColor = Palette.Pink
                }
                preflight.warning != null -> {
                    statusText = preflight.warning
                    statusColor = Palette.Yellow
                }
                status.isLoaded && !loaded -> {
                    statusText = stringResource(R.string.local_models_apply_now)
                    statusColor = Palette.TextFaint
                }
                else -> {
                    statusText = stringResource(R.string.local_models_status_ready)
                    statusColor = Palette.Green
                }
            }
        }
    }

    val currentSizeLabel = ModelFamilyGrouping.sizeLabel(card)
    val metaLine = stringResource(
        R.string.local_models_card_meta,
        currentSizeLabel,
        variant?.label ?: "—",
        if (variant != null) PreflightGuard.formatBytes(modelBytes) else "—",
        if (variant != null) PreflightGuard.formatBytes(estimatedRamBytes) else "—",
    )
    val quantOptions = fittingVariants.map { it.label }
    val downloadedVariantIds = entries
        .filter { it.curatedId == card.id && it.exists() }
        .mapNotNull { it.variantId }
        .toSet()
    val quantOptionText: (String) -> String = { label ->
        if (fittingVariants.any { it.label == label && it.id in downloadedVariantIds }) "$label ✓" else label
    }
    val visionToggleLabel = if (visionAvailable) {
        when {
            card.engine == EngineKind.LITERT_LM -> stringResource(R.string.local_models_card_vision_builtin)
            variant?.mmprojFile != null -> stringResource(
                R.string.local_models_card_mmproj_size,
                PreflightGuard.formatBytes(variant.mmprojFile.sizeBytes),
            )
            else -> stringResource(R.string.local_models_vision_check)
        }
    } else {
        ""
    }

    Column(
        modifier = Modifier
            .localCard(active = loaded)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        // Row 1: bold family name + compact engine/capability/MoE badges.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = group.family,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EngineBadge(group.engine.apiLabel)
                if (card.supportsVision) {
                    TagPill(stringResource(R.string.local_models_cap_vision), Palette.Green)
                }
                // Genuine sparse MoE only: dense distills / Gemma / Devstral stay badge-free.
                if (isMoe) {
                    TagPill(stringResource(R.string.local_models_moe_badge), Palette.Yellow)
                }
                if (isMoe && streamingEligible) {
                    TagPill(stringResource(R.string.local_models_moe_stream_badge), Palette.Accent)
                }
            }
        }

        // Row 2: one crisp metadata line + optional 1-line description.
        Spacer(Modifier.height(3.dp))
        Text(
            text = metaLine,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
            color = Palette.TextDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(1.dp))
        Text(
            text = card.summary,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
            color = Palette.TextDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        // Row 3: single inline dropdown-pill row + slim +mmproj/vision checkbox.
        Spacer(Modifier.height(7.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DropdownPill(
                fieldLabel = stringResource(R.string.local_models_size_label),
                selected = currentSizeLabel,
                options = sizeLabels,
                onSelect = { chosen ->
                    sizeLabelState = chosen
                    val nextCards = ModelFamilyGrouping.cardsFor(group, chosen, null)
                    val nextFlavors = nextCards.map { ModelFamilyGrouping.flavorLabel(it) }.distinct()
                    if (currentFlavor !in nextFlavors) {
                        flavorLabelState = nextFlavors.firstOrNull() ?: "Standard"
                    }
                },
            )
            if (flavorLabels.size > 1) {
                DropdownPill(
                    fieldLabel = stringResource(R.string.local_models_flavor),
                    selected = currentFlavor,
                    options = flavorLabels,
                    onSelect = { chosen -> flavorLabelState = chosen },
                )
            }
            DropdownPill(
                fieldLabel = stringResource(R.string.local_models_variant),
                selected = variant?.label ?: "—",
                options = quantOptions,
                enabled = quantOptions.isNotEmpty(),
                optionText = quantOptionText,
                onSelect = { chosenLabel ->
                    variantId = fittingVariants.firstOrNull { it.label == chosenLabel }?.id ?: variantId
                },
            )
        }
        if (visionAvailable && card.engine == EngineKind.LITERT_LM) {
            Spacer(Modifier.height(5.dp))
            SlimCheck(
                checked = effectiveIncludeVision,
                label = visionToggleLabel,
                onChange = { checked -> updateSettings { it.withIncludeVision(checked) } },
            )
        }

        if (variant == null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = statusColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            return@Column
        }

        // Footer: ONE compact status/warning/telemetry line + primary action paired with tune pill.
        Spacer(Modifier.height(7.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (downloading || loading) {
                CircularProgressIndicator(
                    Modifier.size(12.dp),
                    strokeWidth = 2.dp,
                    color = statusColor,
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                color = statusColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (steppedContext != null &&
            installed != null && !loaded && !loading && !unloading
        ) {
            Spacer(Modifier.height(4.dp))
            ChoicePill(
                label = stringResource(
                    R.string.local_models_reduce_context,
                    contextShortLabel(steppedContext),
                ),
                selected = false,
                onClick = { updateSettings { it.withContextSize(steppedContext) } },
            )
        }
        Spacer(Modifier.height(7.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                unloading -> {
                    BigActionButton(
                        label = stringResource(R.string.local_models_unloading_action),
                        enabled = false,
                        primary = true,
                        height = 34.dp,
                        onClick = {},
                    )
                }
                loaded -> {
                    BigActionButton(
                        label = stringResource(R.string.local_models_unload),
                        enabled = true,
                        primary = true,
                        height = 34.dp,
                        onClick = onUnload,
                    )
                }
                loading -> {
                    BigActionButton(
                        label = stringResource(R.string.local_models_phase_loading),
                        enabled = false,
                        primary = true,
                        height = 34.dp,
                        onClick = {},
                    )
                }
                downloading -> {
                    BigActionButton(
                        label = downloadLabel,
                        enabled = false,
                        primary = true,
                        height = 34.dp,
                        onClick = {},
                    )
                }
                installed == null || needsVisionDownload -> {
                    BigActionButton(
                        label = downloadLabel,
                        enabled = preflight.canDownload,
                        primary = true,
                        height = 34.dp,
                        onClick = { onDownload(card, variant, effectiveIncludeVision) },
                    )
                }
                else -> {
                    BigActionButton(
                        label = if (preflight.needsLowRamConfirmation) {
                            stringResource(R.string.local_models_load_anyway)
                        } else {
                            stringResource(R.string.local_models_load)
                        },
                        enabled = preflight.canLoad,
                        primary = true,
                        height = 34.dp,
                        onClick = {
                            onLoad(
                                installed,
                                card,
                                resolved,
                                effectiveIncludeVision,
                                isMoe,
                            )
                        },
                    )
                }
            }

            val tuneShape = RoundedCornerShape(9.dp)
            val backendShort = when (backend) {
                BackendPreference.AUTO -> stringResource(R.string.local_models_backend_short_auto)
                BackendPreference.CPU -> stringResource(R.string.local_models_backend_short_cpu)
                BackendPreference.GPU -> stringResource(R.string.local_models_backend_short_gpu)
                BackendPreference.HYBRID -> stringResource(R.string.local_models_backend_short_hybrid)
                BackendPreference.NPU -> stringResource(R.string.local_models_backend_short_npu)
            }
            val contextShort = if (contextSize % 1024 == 0) {
                "${contextSize / 1024}k"
            } else {
                String.format(Locale.US, "%.1fk", contextSize / 1024.0)
            }
            Row(
                modifier = Modifier
                    .height(34.dp)
                    .clip(tuneShape)
                    .background(if (tuneExpanded) Palette.AccentSoft else Palette.Field)
                    .border(
                        1.dp,
                        if (tuneExpanded) Palette.Accent.copy(alpha = 0.55f) else Palette.BorderSoft,
                        tuneShape,
                    )
                    .clickable { tuneExpanded = !tuneExpanded }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    TermFoldIcons.Gear,
                    contentDescription = stringResource(R.string.local_models_tune_cd),
                    tint = if (tuneExpanded) Palette.Accent else Palette.TextDim,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "$backendShort · $contextShort",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = if (tuneExpanded) Palette.Accent else Palette.Text,
                    maxLines = 1,
                )
            }

            Spacer(Modifier.weight(1f))
            if (installed != null) {
                Text(
                    text = stringResource(R.string.local_models_delete),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.Pink,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onDelete(installed) }
                        .padding(horizontal = 5.dp, vertical = 5.dp),
                )
            }
        }

        // Card-local expandable runtime tuning: keeps the default card compact.
        if (tuneExpanded) {
            Spacer(Modifier.height(8.dp))
            RuntimeTunePanel(
                engine = card.engine,
                runtimeCaps = runtimeCaps,
                resolved = resolved,
                supportsThinking = supportsThinking,
                isMoe = isMoe,
                streamingEligible = streamingEligible,
                npuSupported = npuSupported,
                onHardwareMode = { mode -> updateSettings { it.withHardwareMode(mode) } },
                onThinkingMode = { value -> updateSettings { it.withThinkingMode(value) } },
                onPrecision = { value -> updateSettings { it.withPrecision(value) } },
                onMoeStreaming = { value -> updateSettings { it.withMoeStreaming(value) } },
                onNCpuMoe = { value -> updateSettings { it.withNCpuMoe(value) } },
                onMoeCacheMib = { value -> updateSettings { it.withMoeCacheMib(value) } },
                onContextSize = { value -> updateSettings { it.withContextSize(value) } },
                maxContext = deviceMaxContext,
                onSpeculativeDecoding = { value -> updateSettings { it.withSpeculativeDecoding(value) } },
                mmprojAvailable = visionAvailable,
                onIncludeVision = { value -> updateSettings { it.withIncludeVision(value) } },
            )
        }
    }
}

@Composable
private fun SelectorRow(
    title: String,
    labels: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Spacer(Modifier.height(7.dp))
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
        color = Palette.TextFaint,
    )
    Spacer(Modifier.height(4.dp))
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEach { label ->
            ChoicePill(
                label = label,
                selected = label == selected,
                onClick = { onSelect(label) },
            )
        }
    }
}

@Composable
private fun ExplainBadge(text: String, colour: Color = Palette.TextDim) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
        color = colour,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(colour.copy(alpha = 0.10f))
            .padding(horizontal = 8.dp, vertical = 5.dp),
    )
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
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(17.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(if (checked && enabled) Palette.Accent else Palette.Field)
                .border(
                    1.dp,
                    if (checked && enabled) Palette.Accent else Palette.Border,
                    RoundedCornerShape(5.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (checked && enabled) {
                Icon(TermFoldIcons.Check, null, tint = Palette.OnAccent, modifier = Modifier.size(12.dp))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) Palette.TextDim else Palette.TextFaint,
        )
    }
}

@Composable
private fun BigActionButton(
    label: String,
    enabled: Boolean,
    primary: Boolean,
    modifier: Modifier = Modifier,
    height: Dp = 38.dp,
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
            .height(height)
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

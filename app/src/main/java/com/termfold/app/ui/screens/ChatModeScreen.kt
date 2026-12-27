package com.termfold.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termfold.app.chat.ChatApiMessage
import com.termfold.app.chat.ChatCompaction
import com.termfold.app.chat.ChatCompactionPlanner
import com.termfold.app.chat.ChatCompletionRequest
import com.termfold.app.chat.ChatContextBudget
import com.termfold.app.chat.ChatDatabase
import com.termfold.app.chat.ChatErrorClassifier
import com.termfold.app.chat.ChatExport
import com.termfold.app.chat.ChatHistoryMessage
import com.termfold.app.chat.ChatImages
import com.termfold.app.chat.ChatMessageEntity
import com.termfold.app.chat.ChatPromptPreset
import com.termfold.app.chat.ChatProvider
import com.termfold.app.chat.ChatSseParser
import com.termfold.app.chat.ChatStreamEvent
import com.termfold.app.chat.ChatStreamMeter
import com.termfold.app.chat.ChatStreamStats
import com.termfold.app.chat.ChatThreadEntity
import com.termfold.app.chat.ChatUrls
import com.termfold.app.chat.ChatClient
import com.termfold.app.chat.CompactionPlan
import com.termfold.app.chat.FailoverPool
import com.termfold.app.chat.FailoverResolver
import com.termfold.app.chat.FailoverRouter
import com.termfold.app.chat.ProviderVault
import com.termfold.app.chat.ResolvedFailoverTarget
import com.termfold.app.chat.ResolvedLocalEndpoint
import com.termfold.app.llm.LocalLlmState
import com.termfold.app.llm.LocalLlmStateStore
import com.termfold.app.llm.LocalModelStatusIndicator
import com.termfold.app.llm.LocalModelStatusVisual
import com.termfold.app.llm.LocalModelStore
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.components.BrandMark
import com.termfold.app.ui.components.CompactDropdown
import com.termfold.app.ui.components.LabeledInput
import com.termfold.app.ui.components.Markdown
import com.termfold.app.ui.components.PillAction
import com.termfold.app.ui.components.PrimaryButton
import com.termfold.app.ui.components.StatusDot
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

private data class LiveStream(
    val threadId: String,
    val content: String,
    val reasoning: String,
    val stats: ChatStreamStats,
)

private fun systemPromptFor(thread: ChatThreadEntity): String {
    val preset = ChatPromptPreset.fromId(thread.promptPreset)
    return if (preset == ChatPromptPreset.CUSTOM) thread.systemPrompt.trim() else preset.systemPrompt
}

private fun titleFromPrompt(prompt: String): String =
    prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        ?.take(48)?.ifBlank { null } ?: "New chat"

private fun relativeTime(ms: Long, now: Long = System.currentTimeMillis()): String {
    val diff = (now - ms).coerceAtLeast(0L)
    return when {
        diff < 60_000L -> "now"
        diff < 3_600_000L -> "${diff / 60_000L}m"
        diff < 86_400_000L -> "${diff / 3_600_000L}h"
        diff < 7 * 86_400_000L -> "${diff / 86_400_000L}d"
        else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(ms))
    }
}

internal fun localVisualColor(visual: LocalModelStatusVisual): Color = when (visual) {
    LocalModelStatusVisual.RUNNING -> Palette.Green
    LocalModelStatusVisual.CLI_OFF -> Palette.Yellow
    LocalModelStatusVisual.LOADING -> Palette.Yellow
    LocalModelStatusVisual.ERROR -> Palette.Pink
    LocalModelStatusVisual.IDLE -> Palette.TextFaint
}

private fun localLoaded(state: LocalLlmState): Boolean {
    val status = state.effectiveStatus
    return !status.userRequestedUnload && (status.phase == "loaded" || state.healthConfirmed)
}

private fun localModelName(state: LocalLlmState): String {
    val status = state.effectiveStatus
    return status.modelId?.takeIf { it.isNotBlank() }
        ?: status.modelName?.takeIf { it.isNotBlank() }
        ?: state.lastModelName?.takeIf { it.isNotBlank() }
        ?: "local-model"
}

private fun localContextSize(state: LocalLlmState): Int {
    val status = state.effectiveStatus
    return status.contextSize.takeIf { it > 0 }
        ?: state.lastContextSize.takeIf { it > 0 }
        ?: ChatContextBudget.DEFAULT_LOCAL_CONTEXT
}

private fun threadBackendContext(isLocal: Boolean, localState: LocalLlmState, model: String): Int =
    if (isLocal) localContextSize(localState) else ChatContextBudget.backendContext(false, 0, model)

private fun threadMaxOutput(thread: ChatThreadEntity?, backendContext: Int): Int {
    val explicit = thread?.maxTokens ?: 0
    return if (explicit <= 0) ChatContextBudget.defaultMaxOutputTokens(backendContext) else explicit
}

private fun toHistoryMessages(messages: List<ChatMessageEntity>): List<ChatHistoryMessage> =
    messages.map { ChatHistoryMessage(it.id, it.role, it.content, it.imagesJson) }

private fun selectedTargetForThread(
    thread: ChatThreadEntity,
    providers: List<ChatProvider>,
    localEndpoint: ResolvedLocalEndpoint?,
): ResolvedFailoverTarget? {
    val providerId = thread.providerId ?: "local"
    if (providerId == "local") {
        val local = localEndpoint ?: return null
        return ResolvedFailoverTarget(
            target = com.termfold.app.chat.FailoverTarget("local", "local", local.model, "Local · ${local.model}"),
            endpointUrl = local.endpointUrl,
            apiKey = local.apiKey,
            model = local.model,
            label = "Local · ${local.model}",
            isLocal = true,
        )
    }
    val provider = providers.firstOrNull { it.id == providerId } ?: return null
    val chosen = provider.enabledModels.firstOrNull { it == thread.modelId }
        ?: provider.activeModel.takeIf { it in provider.enabledModels }
        ?: provider.enabledModels.firstOrNull()
        ?: return null
    return ResolvedFailoverTarget(
        target = com.termfold.app.chat.FailoverTarget("cloud:${provider.id}:$chosen", provider.id, chosen, "${provider.name} · $chosen"),
        endpointUrl = provider.endpointUrl,
        apiKey = provider.apiKey,
        model = chosen,
        label = "${provider.name} · $chosen",
        isLocal = false,
    )
}

/** Silent Compaction Pass; falls back to deterministic extractive summary on any error. */
private suspend fun runCompactionPass(
    target: ResolvedFailoverTarget,
    systemPrompt: String,
    existingSummary: String,
    messages: List<ChatHistoryMessage>,
): String {
    if (messages.isEmpty()) return existingSummary
    val prompt = ChatCompaction.compactionMessages(systemPrompt, existingSummary, messages)
    return try {
        val result = ChatClient.complete(
            ChatCompletionRequest(
                endpointUrl = target.endpointUrl,
                apiKey = target.apiKey,
                model = target.model,
                messages = prompt,
                temperature = 0.2,
                maxTokens = 1024,
                thinking = if (target.isLocal) false else null,
                stream = false,
                connectTimeoutMs = 20_000,
                readTimeoutMs = 90_000,
            ),
        )
        ChatCompaction.normalizeSummary(result.content)
            .ifBlank { ChatCompaction.extractiveSummary(existingSummary, messages) }
    } catch (_: Throwable) {
        ChatCompaction.extractiveSummary(existingSummary, messages)
    }
}

/**
 * Kelivo-style native Chat Mode: Room-backed threads/messages, local and cloud OpenAI-compatible
 * providers, streaming SSE with reasoning extraction and live prefill/decode speed, Markdown
 * with syntax-styled code blocks, images, presets and per-chat sampling settings. It renders
 * without touching PRoot so chat is usable before the Linux environment finishes provisioning.
 */
@Composable
fun ChatModeScreen(
    onOpenLocalModels: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val database = remember { ChatDatabase.get(context) }
    val threadDao = remember { database.threadDao() }
    val messageDao = remember { database.messageDao() }

    val allThreads by remember { threadDao.observeAll() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var selectedThreadId by rememberSaveable { mutableStateOf<String?>(null) }
    var freshChat by remember { mutableStateOf(false) }
    val selectedThread = allThreads.firstOrNull { it.id == selectedThreadId }

    val messagesFlow = remember(selectedThreadId) {
        selectedThreadId?.let { messageDao.observeForThread(it) } ?: flowOf(emptyList<ChatMessageEntity>())
    }
    val messages by messagesFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    LaunchedEffect(allThreads, selectedThreadId, freshChat) {
        if (!freshChat && selectedThreadId == null && allThreads.isNotEmpty()) {
            selectedThreadId = allThreads.first().id
        }
    }

    var providers by remember { mutableStateOf<List<ChatProvider>>(emptyList()) }
    var failoverPool by remember { mutableStateOf(FailoverPool()) }
    val failoverRouter = remember { FailoverRouter() }
    LaunchedEffect(Unit) {
        providers = withContext(Dispatchers.IO) { ProviderVault.load(context) }
        failoverPool = withContext(Dispatchers.IO) { ProviderVault.loadFailover(context) }
    }
    val localState by LocalLlmStateStore.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        while (isActive) {
            runCatching { LocalLlmStateStore.refresh(context) }
            delay(2000)
        }
    }

    var pendingProviderId by rememberSaveable { mutableStateOf("local") }
    var pendingModelId by rememberSaveable { mutableStateOf("") }
    var pendingPresetId by rememberSaveable { mutableStateOf(ChatPromptPreset.GENERAL.id) }
    var pendingSystemPrompt by rememberSaveable { mutableStateOf("") }
    var pendingTemperature by rememberSaveable { mutableStateOf(0.7f) }
    var pendingMaxTokens by rememberSaveable { mutableStateOf(0) }
    var pendingThinking by rememberSaveable { mutableStateOf(true) }
    var pendingAutoContinue by rememberSaveable { mutableStateOf(true) }

    val activeProviderId = selectedThread?.providerId ?: pendingProviderId
    val activeModelId = selectedThread?.modelId ?: pendingModelId
    val activePresetId = selectedThread?.promptPreset ?: pendingPresetId
    val activeSystemPrompt = selectedThread?.systemPrompt ?: pendingSystemPrompt
    val activeTemperature = selectedThread?.temperature ?: pendingTemperature
    val activeMaxTokens = selectedThread?.maxTokens ?: pendingMaxTokens
    val activeThinking = selectedThread?.thinkingEnabled ?: pendingThinking
    val activeAutoContinue = selectedThread?.autoContinue ?: pendingAutoContinue

    var drawerOpen by remember { mutableStateOf(false) }
    var drawerQuery by remember { mutableStateOf("") }
    val drawerThreadsFlow = remember(drawerQuery) {
        if (drawerQuery.isBlank()) threadDao.observeAll() else threadDao.search(drawerQuery.trim())
    }
    val drawerThreads by drawerThreadsFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    var pickerOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var showProviders by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ChatThreadEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<ChatThreadEntity?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var inputError by remember { mutableStateOf<String?>(null) }
    var input by rememberSaveable { mutableStateOf("") }
    var attachments by remember { mutableStateOf<List<String>>(emptyList()) }

    var streaming by remember { mutableStateOf<LiveStream?>(null) }
    var streamingJob by remember { mutableStateOf<Job?>(null) }
    val live = streaming?.takeIf { it.threadId == selectedThreadId }
    var compacting by remember { mutableStateOf(false) }
    var activeFailoverLabel by remember { mutableStateOf<String?>(null) }
    var summaryEditorOpen by remember { mutableStateOf(false) }
    var autoScroll by remember { mutableStateOf(true) }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(3200)
            notice = null
        }
    }

    fun stopStreaming() {
        streamingJob?.cancel()
        ChatClient.cancelActive()
    }

    fun updateSelectedThread(transform: (ChatThreadEntity) -> ChatThreadEntity) {
        val id = selectedThreadId ?: return
        scope.launch {
            val current = withContext(Dispatchers.IO) { threadDao.find(id) } ?: return@launch
            withContext(Dispatchers.IO) { threadDao.update(transform(current)) }
        }
    }

    fun startNewChat() {
        stopStreaming()
        freshChat = true
        selectedThreadId = null
        drawerOpen = false
        drawerQuery = ""
        input = ""
        attachments = emptyList()
        inputError = null
        notice = null
    }

    fun compactNow() {
        if (streamingJob != null || streaming != null || compacting) return
        val threadSnapshot = selectedThread ?: return
        val providerSnapshot = providers.toList()
        val localSnapshot = localState
        scope.launch {
            compacting = true
            try {
                val all = withContext(Dispatchers.IO) { messageDao.listForThread(threadSnapshot.id) }
                if (all.isEmpty()) {
                    notice = "Nothing to compact yet."
                    return@launch
                }
                val history = toHistoryMessages(all)
                val uncompacted = ChatCompaction.uncompactedAfter(history, threadSnapshot.compactedUpToMessageId)
                val systemPrompt = systemPromptFor(threadSnapshot)
                val freshLocal = runCatching {
                    withContext(Dispatchers.IO) { LocalLlmStateStore.refresh(context) }
                }.getOrNull() ?: localSnapshot
                val localEndpoint = if (localLoaded(freshLocal)) {
                    val server = withContext(Dispatchers.IO) { LocalModelStore.readServerConfig(context) }
                    ResolvedLocalEndpoint(
                        endpointUrl = ChatUrls.chatEndpoint(server.baseUrl, "/chat/completions"),
                        apiKey = server.token,
                        model = localModelName(freshLocal),
                    )
                } else {
                    null
                }
                val target = selectedTargetForThread(threadSnapshot, providerSnapshot, localEndpoint)
                if (target == null) {
                    inputError = "Pick a provider/model (or load a local model) before compacting."
                    return@launch
                }
                val backendCtx = threadBackendContext(target.isLocal, freshLocal, target.model)
                val maxOut = threadMaxOutput(threadSnapshot, backendCtx)
                val plan = ChatCompactionPlanner.plan(
                    history = uncompacted,
                    systemPrompt = systemPrompt,
                    existingSummary = threadSnapshot.compactedSummary,
                    pendingUserText = "",
                    backendContext = backendCtx,
                    maxOutputTokens = maxOut,
                    force = true,
                )
                if (plan.toSummarize.isEmpty()) {
                    notice = "Recent turns already fit the verbatim tail; nothing older to summarize."
                    return@launch
                }
                val summary = runCompactionPass(
                    target = target,
                    systemPrompt = systemPrompt,
                    existingSummary = threadSnapshot.compactedSummary,
                    messages = plan.toSummarize,
                )
                val lastId = plan.toSummarize.last().id
                val lastCreatedAt = all.firstOrNull { it.id == lastId }?.createdAt ?: 0L
                withContext(Dispatchers.IO) {
                    threadDao.updateCompaction(threadSnapshot.id, summary, lastId, lastCreatedAt)
                }
                notice = "Context compacted · ${plan.toSummarize.size} earlier messages summarized"
            } finally {
                compacting = false
            }
        }
    }

    fun submitPrompt(regenerate: Boolean = false) {
        if (streamingJob != null || streaming != null || compacting) return
        if (!regenerate && input.isBlank() && attachments.isEmpty()) return
        inputError = null
        autoScroll = true
        val promptSnapshot = input.trim()
        val attachmentSnapshot = attachments.toList()
        val providerSnapshot = providers.toList()
        val poolSnapshot = failoverPool
        val localSnapshot = localState
        scope.launch {
            val now = System.currentTimeMillis()
            val existingThread = selectedThread
            val isNewThread = existingThread == null || freshChat
            var thread: ChatThreadEntity = if (isNewThread) {
                ChatThreadEntity(
                    id = UUID.randomUUID().toString(),
                    title = "New chat",
                    createdAt = now,
                    updatedAt = now,
                    providerId = pendingProviderId.ifBlank { "local" },
                    modelId = pendingModelId,
                    systemPrompt = pendingSystemPrompt,
                    promptPreset = pendingPresetId,
                    temperature = pendingTemperature,
                    maxTokens = pendingMaxTokens,
                    thinkingEnabled = pendingThinking,
                    includeHistory = true,
                    autoContinue = pendingAutoContinue,
                )
            } else {
                existingThread!!
            }

            val providerId = thread.providerId ?: "local"

            // ---- Resolve local endpoint + target chain (direct provider or Auto-Failover Pool).
            val needsLocal = providerId == "local" ||
                (providerId == "failover" && poolSnapshot.targets.any { it.isLocal })
            val freshLocal = if (needsLocal || providerId == "failover") {
                runCatching {
                    withContext(Dispatchers.IO) { LocalLlmStateStore.refresh(context) }
                }.getOrNull() ?: localSnapshot
            } else {
                localSnapshot
            }
            val localEndpoint = if (localLoaded(freshLocal)) {
                val server = withContext(Dispatchers.IO) { LocalModelStore.readServerConfig(context) }
                ResolvedLocalEndpoint(
                    endpointUrl = ChatUrls.chatEndpoint(server.baseUrl, "/chat/completions"),
                    apiKey = server.token,
                    model = localModelName(freshLocal),
                )
            } else {
                null
            }

            val resolvedTargets: List<ResolvedFailoverTarget>
            val includeHistory: Boolean
            if (providerId == "failover") {
                val resolved = FailoverResolver.targets(poolSnapshot, providerSnapshot, localEndpoint)
                if (resolved.isEmpty()) {
                    inputError = when {
                        !poolSnapshot.enabled || poolSnapshot.targets.isEmpty() ->
                            "Auto-Failover Pool is empty or disabled. Configure it in Settings → Providers."
                        localEndpoint == null && poolSnapshot.targets.any { it.isLocal } ->
                            "No failover target is available. Load a local model or check the pool's cloud providers."
                        else ->
                            "No failover target is available. Check the pool in Settings → Providers."
                    }
                    return@launch
                }
                val healthyTargets = failoverRouter.healthyTargets(
                    resolved.map { it.target },
                    System.currentTimeMillis(),
                )
                val resolvedById = resolved.associateBy { it.target.id }
                val healthy = healthyTargets.mapNotNull { resolvedById[it.id] }
                if (healthy.isEmpty()) {
                    inputError = "No failover target is available right now. Try again shortly."
                    return@launch
                }
                resolvedTargets = healthy
                includeHistory = true
            } else if (providerId == "local") {
                if (localEndpoint == null) {
                    inputError = "No local model is loaded. Load one in Local Models, or pick a cloud provider."
                    return@launch
                }
                resolvedTargets = listOf(
                    ResolvedFailoverTarget(
                        target = com.termfold.app.chat.FailoverTarget(
                            id = "local",
                            providerId = "local",
                            model = localEndpoint.model,
                            label = "Local",
                        ),
                        endpointUrl = localEndpoint.endpointUrl,
                        apiKey = localEndpoint.apiKey,
                        model = localEndpoint.model,
                        label = "Local · ${localEndpoint.model}",
                        isLocal = true,
                    ),
                )
                includeHistory = true
            } else {
                val cloud = providerSnapshot.firstOrNull { it.id == providerId }
                if (cloud == null) {
                    inputError = "The selected cloud provider is missing. Pick a model/provider in the top bar."
                    return@launch
                }
                val chosen = cloud.enabledModels.firstOrNull { it == thread.modelId }
                    ?: cloud.activeModel.takeIf { it in cloud.enabledModels }
                    ?: cloud.enabledModels.firstOrNull()
                if (chosen == null) {
                    inputError = "${cloud.name} has no enabled models. Open Providers to fetch and tick models."
                    return@launch
                }
                resolvedTargets = listOf(
                    ResolvedFailoverTarget(
                        target = com.termfold.app.chat.FailoverTarget(
                            id = "cloud:${cloud.id}:$chosen",
                            providerId = cloud.id,
                            model = chosen,
                            label = cloud.name,
                        ),
                        endpointUrl = cloud.endpointUrl,
                        apiKey = cloud.apiKey,
                        model = chosen,
                        label = "${cloud.name} · $chosen",
                        isLocal = false,
                    ),
                )
                includeHistory = cloud.includeHistory && thread.includeHistory
            }
            val firstTarget = resolvedTargets.first()

            if (isNewThread) {
                thread = thread.copy(
                    modelId = firstTarget.model,
                    providerId = providerId,
                )
                withContext(Dispatchers.IO) { threadDao.insert(thread) }
                selectedThreadId = thread.id
                freshChat = false
            } else if (providerId != "failover" && thread.modelId != firstTarget.model) {
                thread = thread.copy(modelId = firstTarget.model)
                withContext(Dispatchers.IO) { threadDao.update(thread) }
            }

            val current = withContext(Dispatchers.IO) { messageDao.listForThread(thread.id) }
            val historyMessages: List<ChatMessageEntity>
            if (regenerate) {
                val lastAssistant = current.lastOrNull { it.role == "assistant" }
                if (lastAssistant == null) {
                    inputError = "Nothing to regenerate yet."
                    return@launch
                }
                withContext(Dispatchers.IO) { messageDao.delete(lastAssistant.id) }
                historyMessages = current.filterNot { it.id == lastAssistant.id }
            } else {
                val userEntity = ChatMessageEntity(
                    id = UUID.randomUUID().toString(),
                    threadId = thread.id,
                    role = "user",
                    content = promptSnapshot,
                    createdAt = System.currentTimeMillis(),
                    modelId = thread.modelId,
                    providerId = thread.providerId ?: "local",
                    imagesJson = JSONArray().apply { attachmentSnapshot.forEach { put(it) } }.toString(),
                )
                val generatedTitle = if (thread.title.isBlank() || thread.title == "New chat") {
                    titleFromPrompt(promptSnapshot.ifBlank { "Image prompt" })
                } else {
                    thread.title
                }
                val titleChanged = generatedTitle != thread.title
                withContext(Dispatchers.IO) {
                    messageDao.insert(userEntity)
                    if (titleChanged) {
                        threadDao.update(thread.copy(title = generatedTitle, updatedAt = now))
                    } else {
                        threadDao.touch(thread.id, now)
                    }
                }
                if (titleChanged) thread = thread.copy(title = generatedTitle)
                historyMessages = current + userEntity
            }

            if (!regenerate) {
                input = ""
                attachments = emptyList()
            }

            val systemPrompt = systemPromptFor(thread)
            var history = toHistoryMessages(historyMessages)
            var uncompacted = if (includeHistory) {
                ChatCompaction.uncompactedAfter(history, thread.compactedUpToMessageId)
            } else {
                history.takeLast(1)
            }

            suspend fun applyCompactionPlan(
                activeTarget: ResolvedFailoverTarget,
                compactionPlan: CompactionPlan,
                backendContext: Int,
            ) {
                if (!compactionPlan.shouldCompact || compactionPlan.toSummarize.isEmpty()) return
                compacting = true
                try {
                    val summary = runCompactionPass(
                        target = activeTarget,
                        systemPrompt = systemPrompt,
                        existingSummary = thread.compactedSummary,
                        messages = compactionPlan.toSummarize,
                    )
                    val lastId = compactionPlan.toSummarize.last().id
                    val lastCreatedAt = historyMessages.firstOrNull { it.id == lastId }?.createdAt ?: 0L
                    thread = thread.copy(
                        compactedSummary = summary,
                        compactedUpToMessageId = lastId,
                        compactedUpToCreatedAt = lastCreatedAt,
                    )
                    withContext(Dispatchers.IO) {
                        threadDao.updateCompaction(thread.id, summary, lastId, lastCreatedAt)
                    }
                    history = toHistoryMessages(historyMessages)
                    uncompacted = if (includeHistory) {
                        ChatCompaction.uncompactedAfter(history, lastId)
                    } else {
                        history.takeLast(1)
                    }
                } finally {
                    compacting = false
                }
            }

            fun buildRequestMessages(tail: List<ChatHistoryMessage>): List<ChatApiMessage> =
                ChatCompaction.buildRequestMessages(
                    systemPrompt = systemPrompt,
                    summary = thread.compactedSummary,
                    tail = tail,
                    includeHistory = includeHistory,
                )

            val firstBackendCtx = threadBackendContext(firstTarget.isLocal, freshLocal, firstTarget.model)
            val firstMaxOut = threadMaxOutput(thread, firstBackendCtx)
            val initialPlan = ChatCompactionPlanner.plan(
                history = uncompacted,
                systemPrompt = systemPrompt,
                existingSummary = thread.compactedSummary,
                pendingUserText = "",
                backendContext = firstBackendCtx,
                maxOutputTokens = firstMaxOut,
            )
            if (includeHistory) {
                applyCompactionPlan(firstTarget, initialPlan, firstBackendCtx)
            }

            var baseMessages = buildRequestMessages(uncompacted)
            if (baseMessages.none { it.role == "user" }) {
                inputError = "Add a user message first."
                return@launch
            }
            val promptChars = baseMessages.sumOf { it.text.length }
            val meter = ChatStreamMeter(promptChars)
            val content = StringBuilder()
            val reasoning = StringBuilder()
            var failureMessage: String? = null
            var targetIndex = 0
            var activeTarget = firstTarget
            var hops = 0
            var overflowRetried = false
            val job = coroutineContext[Job]
            streamingJob = job
            streaming = LiveStream(thread.id, "", "", meter.snapshot())
            if (providerId == "failover") activeFailoverLabel = activeTarget.label
            try {
                var requestMessages = baseMessages
                while (true) {
                    val targetCtx = threadBackendContext(activeTarget.isLocal, freshLocal, activeTarget.model)
                    val maxOutput = if (thread.maxTokens <= 0) {
                        ChatContextBudget.defaultMaxOutputTokens(targetCtx)
                    } else {
                        thread.maxTokens
                    }
                    val request = ChatCompletionRequest(
                        endpointUrl = activeTarget.endpointUrl,
                        apiKey = activeTarget.apiKey,
                        model = activeTarget.model,
                        messages = requestMessages,
                        temperature = thread.temperature.toDouble(),
                        maxTokens = maxOutput,
                        thinking = if (activeTarget.isLocal) thread.thinkingEnabled else null,
                        stream = true,
                    )
                    var attemptFailure: ChatStreamEvent.Failure? = null
                    var attemptFinish: String? = null
                    try {
                        ChatClient.stream(request).collect { event ->
                            when (event) {
                                is ChatStreamEvent.Content -> {
                                    content.append(event.text)
                                    meter.onToken(event.text.length)
                                    streaming = streaming?.copy(content = content.toString(), stats = meter.snapshot())
                                }
                                is ChatStreamEvent.Reasoning -> {
                                    reasoning.append(event.text)
                                    meter.onToken(event.text.length)
                                    streaming = streaming?.copy(reasoning = reasoning.toString(), stats = meter.snapshot())
                                }
                                is ChatStreamEvent.Usage -> {
                                    meter.onUsage(event.promptTokens, event.completionTokens)
                                    streaming = streaming?.copy(stats = meter.snapshot())
                                }
                                is ChatStreamEvent.Failure -> {
                                    attemptFailure = event
                                }
                                is ChatStreamEvent.Done -> {
                                    if (event.finishReason != null) attemptFinish = event.finishReason
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        if (job?.isCancelled != true) {
                            attemptFailure = ChatStreamEvent.Failure(
                                message = ChatClient.friendlyError(t),
                                statusCode = null,
                                retryable = content.isEmpty() && reasoning.isEmpty(),
                                beforeStream = content.isEmpty() && reasoning.isEmpty(),
                            )
                        }
                    }

                    val fail = attemptFailure
                    if (fail != null) {
                        val beforeOutput = content.isEmpty() && reasoning.isEmpty()
                        // Failover rotation: 429/402/502/503/504 or connection timeout before stream.
                        if (fail.retryable && fail.beforeStream && beforeOutput && targetIndex < resolvedTargets.lastIndex) {
                            failoverRouter.markFailure(activeTarget.target.id, System.currentTimeMillis())
                            targetIndex++
                            activeTarget = resolvedTargets[targetIndex]
                            activeFailoverLabel = activeTarget.label
                            requestMessages = baseMessages
                            continue
                        }
                        // Context / n_ctx overflow: tighter compaction then retry once.
                        if (!overflowRetried && fail.beforeStream && beforeOutput &&
                            ChatErrorClassifier.isContextOverflow(fail.statusCode, fail.message)
                        ) {
                            overflowRetried = true
                            if (uncompacted.size > 1) {
                                val keepCount = if (uncompacted.size > 2) 2 else 1
                                val tight = CompactionPlan(
                                    shouldCompact = true,
                                    estimatedTokens = 0,
                                    usableTokens = 256,
                                    toSummarize = uncompacted.dropLast(keepCount),
                                    tail = uncompacted.takeLast(keepCount),
                                )
                                if (tight.toSummarize.isNotEmpty()) {
                                    applyCompactionPlan(
                                        activeTarget,
                                        tight,
                                        threadBackendContext(activeTarget.isLocal, freshLocal, activeTarget.model),
                                    )
                                    baseMessages = buildRequestMessages(uncompacted)
                                    requestMessages = baseMessages
                                    continue
                                }
                            }
                        }
                        if (fail.statusCode != null && ChatErrorClassifier.isFailoverStatus(fail.statusCode)) {
                            failoverRouter.markFailure(activeTarget.target.id, System.currentTimeMillis())
                        }
                        failureMessage = fail.message
                        break
                    }

                    failoverRouter.markSuccess(activeTarget.target.id)
                    // Auto-continue long replies that hit max_tokens (finish_reason == "length").
                    if (ChatCompaction.shouldAutoContinue(attemptFinish, thread.autoContinue, hops) &&
                        content.isNotBlank()
                    ) {
                        hops++
                        requestMessages = ChatCompaction.continuationMessages(
                            base = baseMessages,
                            assistantSoFar = content.toString(),
                        )
                        continue
                    }
                    break
                }
            } catch (_: CancellationException) {
                // Stopped by the user: persist partial output below.
            } finally {
                val stats = meter.snapshot()
                val text = content.toString()
                val thought = reasoning.toString()
                if (text.isNotBlank() || thought.isNotBlank() || failureMessage != null) {
                    val assistant = ChatMessageEntity(
                        id = UUID.randomUUID().toString(),
                        threadId = thread.id,
                        role = "assistant",
                        content = text,
                        reasoning = thought,
                        createdAt = System.currentTimeMillis(),
                        modelId = activeTarget.model,
                        providerId = providerId,
                        promptTokens = stats.promptTokens,
                        completionTokens = stats.completionTokens,
                        prefillTokensPerSec = stats.prefillTokensPerSec,
                        decodeTokensPerSec = stats.decodeTokensPerSec,
                        error = failureMessage,
                    )
                    withContext(NonCancellable + Dispatchers.IO) {
                        messageDao.insert(assistant)
                        threadDao.touch(thread.id, System.currentTimeMillis())
                    }
                }
                // Refresh the live LocalLlm status right after the stream finishes: never let the
                // Chat pill reset to Unloaded while the local model is still loaded in memory.
                withContext(NonCancellable + Dispatchers.IO) {
                    if (providerId == "local" || providerId == "failover") {
                        runCatching { LocalLlmStateStore.refresh(context) }
                    }
                }
                if (streaming?.threadId == thread.id) streaming = null
                if (streamingJob === job) streamingJob = null
                compacting = false
            }
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val dataUri = withContext(Dispatchers.IO) { ChatImages.toDataUri(context, uri) }
                if (dataUri != null) {
                    attachments = attachments + dataUri
                    inputError = null
                } else {
                    inputError = "Could not read that image (max 12 MB)."
                }
            }
        }
    }

    val localStatus = localState.effectiveStatus
    val localBackendLabel = LocalModelStatusIndicator.backendShortLabel(localStatus.backend ?: localState.lastBackend)
    val localModelLabel = localStatus.modelName?.takeIf { it.isNotBlank() }
        ?: localStatus.modelId?.takeIf { it.isNotBlank() }
        ?: localState.lastModelName?.takeIf { it.isNotBlank() }
        ?: "No model"
    val activeCloud = providers.firstOrNull { it.id == activeProviderId }
    val failoverReady = failoverPool.enabled && failoverPool.targets.isNotEmpty()
    val pickerLabel = when {
        activeProviderId == "local" -> "Local · $localModelLabel · ${localState.statusLabel} · $localBackendLabel"
        activeProviderId == "failover" -> buildString {
            append("Auto-Failover")
            if (!failoverReady) {
                append(" · not configured")
            } else {
                append(" · ${failoverPool.targets.size} target${if (failoverPool.targets.size == 1) "" else "s"}")
            }
            activeFailoverLabel?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
        }
        activeCloud != null -> buildString {
            append(activeCloud.name)
            append(" · ")
            append(activeModelId.ifBlank { activeCloud.activeModel }.ifBlank { "choose model" })
            if (!activeCloud.includeHistory) append(" · current message only")
        }
        else -> "Provider missing · tap to choose"
    }
    val providerDotColor = when {
        activeProviderId == "local" -> localVisualColor(localState.visual)
        activeProviderId == "failover" -> if (failoverReady) Palette.Green else Palette.Yellow
        activeCloud != null -> if (activeCloud.enabledModels.isEmpty()) Palette.Yellow else Palette.Blue
        else -> Palette.Pink
    }
    val activeBackendContext = when {
        activeProviderId == "local" -> localContextSize(localState)
        activeProviderId == "failover" -> {
            val firstTarget = failoverPool.targets.firstOrNull()
            if (firstTarget?.isLocal == true) {
                localContextSize(localState)
            } else {
                val firstCloudModel = failoverPool.targets.firstNotNullOfOrNull { target ->
                    if (target.isLocal) null else target.model.takeIf { it.isNotBlank() }
                        ?: providers.firstOrNull { it.id == target.providerId }?.let { provider ->
                            provider.enabledModels.firstOrNull() ?: provider.activeModel.takeIf { it.isNotBlank() }
                        }
                }
                ChatContextBudget.backendContext(false, 0, firstCloudModel.orEmpty())
            }
        }
        else -> ChatContextBudget.backendContext(
            false,
            0,
            activeCloud?.let { provider -> activeModelId.ifBlank { provider.activeModel } }.orEmpty(),
        )
    }
    val activeMaxIsAuto = activeMaxTokens <= 0
    val activeEffectiveMaxTokens = if (activeMaxIsAuto) {
        ChatContextBudget.defaultMaxOutputTokens(activeBackendContext)
    } else {
        activeMaxTokens
    }
    val contextEstimate = remember(messages, selectedThread, activeBackendContext, activeEffectiveMaxTokens, input) {
        val history = toHistoryMessages(messages)
        val uncompacted = ChatCompaction.uncompactedAfter(history, selectedThread?.compactedUpToMessageId)
        ChatCompactionPlanner.estimateRequestTokens(
            systemPrompt = selectedThread?.let { systemPromptFor(it) }.orEmpty(),
            summary = selectedThread?.compactedSummary.orEmpty(),
            history = uncompacted,
            pendingUserText = if (selectedThread == null && input.isNotBlank()) input.trim() else "",
        )
    }
    val threadTitle = selectedThread?.title?.takeIf { it.isNotBlank() } ?: "New Chat"
    val canSend = (input.isNotBlank() || attachments.isNotEmpty()) && !compacting
    val isStreamingHere = streaming != null
    val providerLabelFor: (ChatThreadEntity) -> String = { thread ->
        val pid = thread.providerId ?: "local"
        val name = when (pid) {
            "local" -> "Local"
            "failover" -> "Auto-Failover"
            else -> providers.firstOrNull { it.id == pid }?.name ?: pid
        }
        if (pid == "failover") name else "$name · ${thread.modelId?.takeIf { it.isNotBlank() } ?: "auto"}"
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Palette.Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.End + WindowInsetsSides.Bottom))
            .imePadding(),
    ) {
        if (showProviders) {
            ProvidersScreen(
                onBack = {
                    showProviders = false
                    scope.launch {
                        providers = withContext(Dispatchers.IO) { ProviderVault.load(context) }
                        failoverPool = withContext(Dispatchers.IO) { ProviderVault.loadFailover(context) }
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onChanged = { providers = it },
            )
        } else {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    // ---- Top bar: chats button, title, chat settings and provider vault.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .padding(start = 4.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BareIconButton(
                            icon = TermFoldIcons.History,
                            contentDescription = "Open chat list",
                            onClick = { drawerOpen = true },
                            size = 38,
                        )
                        Text(
                            text = threadTitle,
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
                            color = Palette.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 2.dp)
                                .clickable(enabled = selectedThread != null) {
                                    renameTarget = selectedThread
                                },
                        )
                        BareIconButton(
                            icon = TermFoldIcons.Sliders,
                            contentDescription = "Chat settings",
                            onClick = { settingsOpen = true },
                            size = 36,
                            tint = Palette.TextDim,
                        )
                        BareIconButton(
                            icon = TermFoldIcons.Key,
                            contentDescription = "API providers",
                            onClick = { showProviders = true },
                            size = 36,
                            tint = Palette.TextDim,
                        )
                    }
                    // ---- Live model/provider picker chip with local status + backend.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp)
                            .padding(bottom = 6.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(Palette.Card)
                            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(11.dp))
                            .clickable { pickerOpen = true }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StatusDot(color = providerDotColor, size = 8)
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = pickerLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                            color = Palette.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isStreamingHere) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = when {
                                    compacting && live?.content.isNullOrEmpty() && live?.reasoning.isNullOrEmpty() -> "compacting"
                                    live?.content.isNullOrEmpty() && !live?.reasoning.isNullOrEmpty() -> "thinking"
                                    else -> "streaming"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.Yellow,
                            )
                        } else if (compacting) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "compacting",
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.Yellow,
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            TermFoldIcons.ChevronDown,
                            contentDescription = null,
                            tint = Palette.TextFaint,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    // ---- Compact live context meter + manual compaction + active failover badge.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp)
                            .padding(bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = ChatContextBudget.formatMeter(
                                        usedTokens = contextEstimate,
                                        backendContext = activeBackendContext,
                                        auto = activeMaxIsAuto,
                                    ),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.5.sp),
                                    color = Palette.TextFaint,
                                )
                                if (!selectedThread?.compactedSummary.isNullOrBlank()) {
                                    Text(
                                        text = " · summarized",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                        color = Palette.Purple,
                                    )
                                }
                            }
                            if (activeProviderId == "failover" && !activeFailoverLabel.isNullOrBlank()) {
                                Text(
                                    text = "Failover active · $activeFailoverLabel",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = Palette.Blue,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (compacting) {
                            Text(
                                text = "Compacting…",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                color = Palette.Yellow,
                            )
                        } else {
                            Text(
                                text = "Compact now",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                                color = Palette.Accent,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = selectedThread != null && streaming == null) { compactNow() }
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }

                    // ---- Messages or empty state.
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (messages.isEmpty() && live == null) {
                            EmptyChatState { suggestion ->
                                input = suggestion
                                inputError = null
                            }
                        } else {
                            val listState = rememberLazyListState()
                            var programmaticScroll by remember { mutableStateOf(false) }
                            val atBottom by remember {
                                derivedStateOf {
                                    val info = listState.layoutInfo
                                    info.totalItemsCount == 0 ||
                                        (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 1
                                }
                            }
                            // Pause auto-scroll as soon as the user drags up; resume at bottom or on send.
                            LaunchedEffect(listState) {
                                snapshotFlow { listState.isScrollInProgress to atBottom }
                                    .collect { (scrolling, bottom) ->
                                        if (scrolling && !programmaticScroll) autoScroll = bottom
                                    }
                            }
                            val compactedPointerId = selectedThread?.compactedUpToMessageId
                            val hasSummary = !selectedThread?.compactedSummary.isNullOrBlank()
                            val pointerIndex = if (hasSummary && compactedPointerId != null) {
                                messages.indexOfFirst { it.id == compactedPointerId }
                            } else {
                                -1
                            }
                            val hasDivider = pointerIndex >= 0
                            val totalItems = messages.size + (if (hasDivider) 1 else 0) + (if (live != null) 1 else 0)
                            LaunchedEffect(messages.size, live?.content?.length, live?.reasoning?.length, autoScroll, totalItems) {
                                if (!autoScroll || totalItems <= 0) return@LaunchedEffect
                                programmaticScroll = true
                                try {
                                    runCatching { listState.animateScrollToItem(totalItems - 1) }
                                    delay(40)
                                } finally {
                                    programmaticScroll = false
                                }
                            }
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                messages.forEachIndexed { index, message ->
                                    val isLast = message.id == messages.lastOrNull()?.id
                                    item(key = message.id) {
                                        ChatMessageBubble(
                                            role = message.role,
                                            content = message.content,
                                            reasoning = message.reasoning,
                                            images = remember(message.imagesJson) { ChatExport.imageList(message.imagesJson) },
                                            stats = ChatStreamStats(
                                                promptTokens = message.promptTokens,
                                                completionTokens = message.completionTokens,
                                                prefillTokensPerSec = message.prefillTokensPerSec,
                                                decodeTokensPerSec = message.decodeTokensPerSec,
                                            ),
                                            error = message.error,
                                            modelLabel = message.modelId,
                                            isStreaming = false,
                                            canRegenerate = isLast && message.role == "assistant" && message.id == messages.lastOrNull()?.id && !isStreamingHere,
                                            onRegenerate = { submitPrompt(regenerate = true) },
                                        )
                                    }
                                    if (index == pointerIndex) {
                                        val turns = messages.take(index + 1).count { it.role == "user" }
                                        item(key = "compaction-divider") {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(Palette.Purple.copy(alpha = 0.10f))
                                                    .border(1.dp, Palette.Purple.copy(alpha = 0.28f), RoundedCornerShape(10.dp))
                                                    .clickable { summaryEditorOpen = true }
                                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(
                                                    TermFoldIcons.History,
                                                    contentDescription = null,
                                                    tint = Palette.Purple,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    text = "Context compacted · $turns earlier turn${if (turns == 1) "" else "s"} summarized",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                                    color = Palette.Purple,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                Icon(
                                                    TermFoldIcons.Pencil,
                                                    contentDescription = "View or edit summary",
                                                    tint = Palette.Purple,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                                if (live != null) {
                                    item(key = "live-stream") {
                                        ChatMessageBubble(
                                            role = "assistant",
                                            content = live.content,
                                            reasoning = live.reasoning,
                                            images = emptyList(),
                                            stats = live.stats,
                                            error = null,
                                            modelLabel = activeModelId.ifBlank { localStatus.modelId },
                                            isStreaming = true,
                                            canRegenerate = false,
                                            onRegenerate = {},
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // ---- Notice / error / attachments / composer.
                    notice?.let { message ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 2.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.AccentSoft)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.Accent,
                                modifier = Modifier.weight(1f),
                            )
                            BareIconButton(
                                TermFoldIcons.Close,
                                "Dismiss",
                                onClick = { notice = null },
                                size = 24,
                                tint = Palette.Accent,
                            )
                        }
                    }
                    inputError?.let { error ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 2.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.Pink.copy(alpha = 0.12f))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = error,
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.Pink,
                                modifier = Modifier.weight(1f),
                            )
                            BareIconButton(
                                TermFoldIcons.Close,
                                "Dismiss error",
                                onClick = { inputError = null },
                                size = 24,
                                tint = Palette.Pink,
                            )
                        }
                    }
                    if (attachments.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            attachments.forEachIndexed { index, dataUri ->
                                Box(Modifier.size(52.dp)) {
                                    ImagePreview(
                                        dataUri = dataUri,
                                        modifier = Modifier
                                            .size(52.dp)
                                            .clip(RoundedCornerShape(9.dp)),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .size(18.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(Palette.Pink)
                                            .clickable { attachments = attachments.filterIndexed { i, _ -> i != index } },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            TermFoldIcons.Close,
                                            contentDescription = "Remove attachment",
                                            tint = Color.White,
                                            modifier = Modifier.size(11.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        BareIconButton(
                            icon = TermFoldIcons.Image,
                            contentDescription = "Attach image",
                            onClick = { imagePicker.launch("image/*") },
                            size = 38,
                            tint = Palette.TextDim,
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 42.dp, max = 132.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Palette.Field)
                                .border(1.dp, Palette.BorderSoft, RoundedCornerShape(14.dp))
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            BasicTextField(
                                value = input,
                                onValueChange = { input = it; if (inputError != null) inputError = null },
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = Palette.Text, lineHeight = 20.sp),
                                cursorBrush = SolidColor(Palette.Accent),
                                maxLines = 5,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                keyboardActions = KeyboardActions(onSend = {
                                    if (!isStreamingHere && canSend) submitPrompt(false)
                                }),
                                modifier = Modifier.fillMaxWidth(),
                                decorationBox = { inner ->
                                    if (input.isEmpty()) {
                                        Text(
                                            text = "Message…",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = Palette.TextFaint,
                                        )
                                    }
                                    inner()
                                },
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(
                                modifier = Modifier
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (activeThinking) Palette.AccentSoft else Palette.Field)
                                    .border(1.dp, if (activeThinking) Palette.Accent.copy(alpha = .6f) else Palette.BorderSoft, RoundedCornerShape(9.dp))
                                    .clickable {
                                        if (selectedThread != null) {
                                            updateSelectedThread { it.copy(thinkingEnabled = !it.thinkingEnabled) }
                                        } else {
                                            pendingThinking = !pendingThinking
                                        }
                                    }
                                    .padding(horizontal = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    TermFoldIcons.Sparkle,
                                    contentDescription = null,
                                    tint = if (activeThinking) Palette.Accent else Palette.TextFaint,
                                    modifier = Modifier.size(13.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = "Think",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (activeThinking) Palette.Accent else Palette.TextFaint,
                                    maxLines = 1,
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(
                                        when {
                                            isStreamingHere -> Palette.Pink
                                            canSend -> Palette.Accent
                                            else -> Palette.Field
                                        },
                                    )
                                    .clickable(enabled = isStreamingHere || canSend) {
                                        if (isStreamingHere) stopStreaming() else submitPrompt(false)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (isStreamingHere) TermFoldIcons.Stop else TermFoldIcons.Send,
                                    contentDescription = if (isStreamingHere) "Stop generation" else "Send",
                                    tint = when {
                                        isStreamingHere -> Color.White
                                        canSend -> Palette.OnAccent
                                        else -> Palette.TextFaint
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }

                // ---- Thread drawer.
                AnimatedVisibility(
                    visible = drawerOpen,
                    enter = fadeIn() + slideInHorizontally { -it },
                    exit = fadeOut() + slideOutHorizontally { -it },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.48f))
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                    drawerOpen = false
                                    drawerQuery = ""
                                },
                        )
                        Column(
                            modifier = Modifier
                                .width(302.dp)
                                .fillMaxHeight()
                                .background(Palette.Bg)
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                                .padding(top = 6.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Chats",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = Palette.Text,
                                    modifier = Modifier.weight(1f),
                                )
                                PillAction(
                                    text = "New",
                                    icon = TermFoldIcons.Plus,
                                    onClick = { startNewChat() },
                                    primary = true,
                                )
                                Spacer(Modifier.width(4.dp))
                                BareIconButton(
                                    icon = TermFoldIcons.Close,
                                    contentDescription = "Close chat list",
                                    onClick = { drawerOpen = false; drawerQuery = "" },
                                    size = 32,
                                    tint = Palette.TextDim,
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            SearchField(
                                query = drawerQuery,
                                onQueryChange = { drawerQuery = it },
                                placeholder = "Search chats and messages…",
                                modifier = Modifier.padding(horizontal = 12.dp),
                            )
                            Spacer(Modifier.height(8.dp))
                            if (drawerThreads.isEmpty()) {
                                Text(
                                    text = if (drawerQuery.isBlank()) "No chats yet. Start one above." else "No chats match \"$drawerQuery\".",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.TextFaint,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                )
                            } else {
                                LazyColumn(
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    items(drawerThreads, key = { it.id }) { thread ->
                                        val selected = thread.id == selectedThreadId && !freshChat
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(11.dp))
                                                .background(if (selected) Palette.CardPressed else Palette.Card)
                                                .clickable {
                                                    freshChat = false
                                                    selectedThreadId = thread.id
                                                    drawerOpen = false
                                                    drawerQuery = ""
                                                    inputError = null
                                                }
                                                .padding(start = 10.dp, end = 2.dp, top = 7.dp, bottom = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    text = thread.title.ifBlank { "New chat" },
                                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                                    color = Palette.Text,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    text = "${relativeTime(thread.updatedAt)} · ${providerLabelFor(thread)}",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                    color = Palette.TextFaint,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            BareIconButton(
                                                TermFoldIcons.SaveToDevice,
                                                "Export Markdown",
                                                onClick = {
                                                    scope.launch {
                                                        val list = withContext(Dispatchers.IO) { messageDao.listForThread(thread.id) }
                                                        val file = withContext(Dispatchers.IO) {
                                                            ChatExport.exportFile(context, thread, list)
                                                        }
                                                        ChatExport.shareMarkdown(context, file, thread.title)
                                                        notice = "Markdown exported: ${file.name}"
                                                    }
                                                },
                                                size = 28,
                                                tint = Palette.TextFaint,
                                            )
                                            BareIconButton(
                                                TermFoldIcons.Pencil,
                                                "Rename chat",
                                                onClick = { renameTarget = thread },
                                                size = 28,
                                                tint = Palette.TextFaint,
                                            )
                                            BareIconButton(
                                                TermFoldIcons.Trash,
                                                "Delete chat",
                                                onClick = { deleteTarget = thread },
                                                size = 28,
                                                tint = Palette.Pink,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ---- Model & provider picker.
        if (pickerOpen && !showProviders) {
            ModelPickerDialog(
                localState = localState,
                providers = providers,
                failoverPool = failoverPool,
                selectedProviderId = activeProviderId,
                selectedModelId = activeModelId,
                onDismiss = { pickerOpen = false },
                onSelect = { providerId, modelId ->
                    pickerOpen = false
                    if (selectedThread != null) {
                        updateSelectedThread { it.copy(providerId = providerId, modelId = modelId) }
                    } else {
                        pendingProviderId = providerId
                        pendingModelId = modelId
                    }
                },
                onManageProviders = {
                    pickerOpen = false
                    showProviders = true
                },
                onOpenLocalModels = {
                    pickerOpen = false
                    onOpenLocalModels()
                },
            )
        }

        // ---- Per-chat system prompt / sampling settings.
        if (settingsOpen && !showProviders) {
            ChatSettingsDialog(
                initialPresetId = activePresetId,
                initialSystemPrompt = activeSystemPrompt,
                initialTemperature = activeTemperature,
                initialMaxTokens = activeMaxTokens,
                initialThinking = activeThinking,
                initialAutoContinue = activeAutoContinue,
                backendContext = activeBackendContext,
                estimatedTokens = contextEstimate,
                hasSummary = !selectedThread?.compactedSummary.isNullOrBlank(),
                onCompactNow = {
                    settingsOpen = false
                    compactNow()
                },
                onDismiss = { settingsOpen = false },
                onSave = { presetId, systemPrompt, temperature, maxTokens, thinking, autoContinue ->
                    settingsOpen = false
                    if (selectedThread != null) {
                        updateSelectedThread {
                            it.copy(
                                promptPreset = presetId,
                                systemPrompt = systemPrompt,
                                temperature = temperature,
                                maxTokens = maxTokens,
                                thinkingEnabled = thinking,
                                autoContinue = autoContinue,
                            )
                        }
                    } else {
                        pendingPresetId = presetId
                        pendingSystemPrompt = systemPrompt
                        pendingTemperature = temperature
                        pendingMaxTokens = maxTokens
                        pendingThinking = thinking
                        pendingAutoContinue = autoContinue
                    }
                },
            )
        }
    }

    renameTarget?.let { target ->
        ChatRenameDialog(
            initial = target.title.ifBlank { "New chat" },
            onDismiss = { renameTarget = null },
            onConfirm = { title ->
                renameTarget = null
                scope.launch {
                    val trimmed = title.trim().take(80)
                    if (trimmed.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            threadDao.update(target.copy(title = trimmed, updatedAt = System.currentTimeMillis()))
                        }
                    }
                }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = Palette.CardElevated,
            title = { Text("Delete chat?", color = Palette.Text, style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "Delete \"${target.title.ifBlank { "New chat" }}\" and all of its messages? This cannot be undone.",
                    color = Palette.TextDim,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    if (streaming?.threadId == target.id) stopStreaming()
                    scope.launch {
                        withContext(Dispatchers.IO) { threadDao.delete(target.id) }
                        if (selectedThreadId == target.id) {
                            selectedThreadId = null
                            freshChat = true
                        }
                    }
                }) {
                    Text("Delete", color = Palette.Pink, style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel", color = Palette.TextDim, style = MaterialTheme.typography.labelLarge)
                }
            },
        )
    }

    if (summaryEditorOpen) {
        val thread = selectedThread
        if (thread != null && thread.compactedSummary.isNotBlank()) {
            ChatSummaryDialog(
                initialSummary = thread.compactedSummary,
                onDismiss = { summaryEditorOpen = false },
                onSave = { edited ->
                    summaryEditorOpen = false
                    updateSelectedThread { it.copy(compactedSummary = edited.trim()) }
                },
            )
        }
    }
}

@Composable
private fun EmptyChatState(onSuggestion: (String) -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 26.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        BrandMark(size = 42.dp, alpha = 0.86f)
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Start a conversation",
            style = MaterialTheme.typography.titleMedium,
            color = Palette.Text,
        )
        Spacer(Modifier.height(5.dp))
        Text(
            text = "Local or encrypted cloud models · streaming Markdown · reasoning · images",
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextFaint,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        listOf(
            "Explain Kotlin coroutines with a short example",
            "Review this Android crash stack trace",
            "Write a bash script to back up a folder",
        ).forEach { suggestion ->
            Spacer(Modifier.height(6.dp))
            PillAction(
                text = suggestion,
                onClick = { onSuggestion(suggestion) },
                icon = TermFoldIcons.Sparkle,
            )
        }
    }
}

@Composable
private fun ChatMessageBubble(
    role: String,
    content: String,
    reasoning: String,
    images: List<String>,
    stats: ChatStreamStats,
    error: String?,
    modelLabel: String?,
    isStreaming: Boolean,
    canRegenerate: Boolean,
    onRegenerate: () -> Unit,
) {
    val context = LocalContext.current
    val isUser = role == "user"
    var reasoningOpen by remember { mutableStateOf(false) }

    fun copy(text: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("chat message", text))
    }

    if (isUser) {
        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            if (images.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = if (content.isNotBlank()) 5.dp else 0.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    images.forEach { dataUri ->
                        ImagePreview(
                            dataUri = dataUri,
                            modifier = Modifier
                                .height(130.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .border(1.dp, Palette.BorderSoft, RoundedCornerShape(11.dp)),
                        )
                    }
                }
            }
            if (content.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.88f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Palette.Accent.copy(alpha = 0.17f))
                        .border(1.dp, Palette.Accent.copy(alpha = 0.30f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = content,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Text,
                    )
                }
            }
            Row(
                modifier = Modifier.padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BareIconButton(
                    TermFoldIcons.Copy,
                    "Copy message",
                    onClick = { copy(content) },
                    size = 26,
                    tint = Palette.TextFaint,
                )
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Assistant",
                style = MaterialTheme.typography.labelSmall,
                color = Palette.TextFaint,
            )
            if (!modelLabel.isNullOrBlank()) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = modelLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            BareIconButton(
                TermFoldIcons.Copy,
                "Copy message",
                onClick = { copy(if (content.isNotBlank()) content else reasoning) },
                size = 28,
                tint = Palette.TextFaint,
            )
            if (canRegenerate) {
                BareIconButton(
                    TermFoldIcons.Refresh,
                    "Regenerate response",
                    onClick = onRegenerate,
                    size = 28,
                    tint = Palette.TextDim,
                )
            }
        }
        if (reasoning.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(Palette.Card)
                    .border(1.dp, Palette.BorderSoft, RoundedCornerShape(11.dp))
                    .clickable { reasoningOpen = !reasoningOpen }
                    .padding(horizontal = 9.dp, vertical = 7.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (reasoningOpen) TermFoldIcons.ChevronDown else TermFoldIcons.ChevronRight,
                        contentDescription = if (reasoningOpen) "Collapse thought" else "Expand thought",
                        tint = Palette.Purple,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = if (isStreaming && content.isBlank()) "Thinking…" else "Thought / Reasoning",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Purple,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${reasoning.length} ch",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
                if (reasoningOpen) {
                    Spacer(Modifier.height(6.dp))
                    Markdown(
                        text = reasoning,
                        color = Palette.TextDim,
                        secondary = Palette.TextFaint,
                        bodyStyle = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        if (content.isNotBlank()) {
            Markdown(
                text = content,
                modifier = Modifier.fillMaxWidth(),
                color = Palette.Text,
                bodyStyle = MaterialTheme.typography.bodyMedium,
            )
        } else if (isStreaming) {
            Text(
                text = "Generating…",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextFaint,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        } else if (error.isNullOrBlank()) {
            Text(
                text = "Empty response",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextFaint,
            )
        }
        if (!error.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Pink,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Palette.Pink.copy(alpha = 0.10f))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            )
        }
        val parts = ArrayList<String>()
        if (stats.promptTokens > 0 || stats.completionTokens > 0) {
            parts += "in ${stats.promptTokens} · out ${stats.completionTokens} tok"
        }
        if (stats.prefillTokensPerSec > 0.0) {
            parts += "prefill ${ChatExport.formatRate(stats.prefillTokensPerSec)} t/s"
        }
        if (stats.decodeTokensPerSec > 0.0) {
            parts += "decode ${ChatExport.formatRate(stats.decodeTokensPerSec)} t/s"
        } else if (isStreaming && stats.completionTokens > 0) {
            parts += "decode measuring…"
        }
        if (parts.isNotEmpty()) {
            Text(
                text = parts.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.5.sp),
                color = Palette.TextFaint,
                modifier = Modifier.padding(top = 5.dp),
            )
        }
    }
}

@Composable
private fun ImagePreview(dataUri: String, modifier: Modifier = Modifier) {
    val bitmap by produceState<Bitmap?>(initialValue = null, dataUri) {
        value = withContext(Dispatchers.IO) { ChatImages.decodeDataUri(dataUri) }
    }
    val image = bitmap
    if (image != null) {
        Image(
            bitmap = image.asImageBitmap(),
            contentDescription = "Attached image",
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier.background(Palette.Field),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                TermFoldIcons.Image,
                contentDescription = null,
                tint = Palette.TextFaint,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ModelPickerDialog(
    localState: LocalLlmState,
    providers: List<ChatProvider>,
    failoverPool: FailoverPool,
    selectedProviderId: String,
    selectedModelId: String,
    onDismiss: () -> Unit,
    onSelect: (String, String) -> Unit,
    onManageProviders: () -> Unit,
    onOpenLocalModels: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val localStatus = localState.effectiveStatus
    val localModel = localStatus.modelName?.takeIf { it.isNotBlank() } ?: localStatus.modelId?.takeIf { it.isNotBlank() } ?: "No model"
    val localBackend = LocalModelStatusIndicator.backendShortLabel(localStatus.backend ?: localState.lastBackend)
    val localSummary = buildString {
        append(localState.statusLabel)
        append(" · ")
        append(localBackend)
        append(" · ")
        append(localModel)
        if (localStatus.contextSize > 0) append(" · ctx ${localStatus.contextSize}")
    }
    val filteredProviders = providers.mapNotNull { provider ->
        val providerMatches = query.isBlank() || provider.name.contains(query.trim(), ignoreCase = true)
        val models = provider.enabledModels.filter { providerMatches || it.contains(query.trim(), ignoreCase = true) }
        if (providerMatches || models.isNotEmpty()) provider to models else null
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Palette.CardElevated)
                    .border(1.dp, Palette.Border, RoundedCornerShape(18.dp))
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Model & Provider",
                        style = MaterialTheme.typography.titleMedium,
                        color = Palette.Text,
                        modifier = Modifier.weight(1f),
                    )
                    BareIconButton(TermFoldIcons.Close, "Close picker", onDismiss, size = 32, tint = Palette.TextDim)
                }
                Spacer(Modifier.height(8.dp))
                SearchField(query = query, onQueryChange = { query = it }, placeholder = "Search providers and models…")
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 410.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(bottom = 4.dp),
                ) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(13.dp))
                                .background(if (selectedProviderId == "local") Palette.AccentSoft else Palette.Card)
                                .border(
                                    1.dp,
                                    if (selectedProviderId == "local") Palette.Accent.copy(alpha = .5f) else Palette.BorderSoft,
                                    RoundedCornerShape(13.dp),
                                )
                                .clickable {
                                    val model = localStatus.modelId ?: localStatus.modelName ?: "local-model"
                                    onSelect("local", model)
                                }
                                .padding(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusDot(color = localVisualColor(localState.visual), size = 8)
                                Spacer(Modifier.width(7.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Local Model", style = MaterialTheme.typography.bodyMedium, color = Palette.Text)
                                    Text(
                                        text = localSummary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Palette.TextFaint,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (selectedProviderId == "local") {
                                    Icon(TermFoldIcons.Check, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
                                }
                            }
                            localStatus.error?.takeIf { it.isNotBlank() }?.let { error ->
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = error,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Palette.Pink,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            PillAction(
                                text = "Open Local Models",
                                icon = TermFoldIcons.Sparkle,
                                onClick = onOpenLocalModels,
                            )
                        }
                    }
                    if (failoverPool.enabled && failoverPool.targets.isNotEmpty()) {
                        item(key = "failover-pool") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(if (selectedProviderId == "failover") Palette.AccentSoft else Palette.Card)
                                    .border(
                                        1.dp,
                                        if (selectedProviderId == "failover") Palette.Accent.copy(alpha = .5f) else Palette.BorderSoft,
                                        RoundedCornerShape(13.dp),
                                    )
                                    .clickable { onSelect("failover", "auto") }
                                    .padding(10.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        TermFoldIcons.Shield,
                                        contentDescription = null,
                                        tint = Palette.Blue,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(7.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = "Auto-Failover Pool",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = Palette.Text,
                                        )
                                        Text(
                                            text = failoverPool.targets.joinToString(" > ") { target ->
                                                target.label.ifBlank {
                                                    if (target.isLocal) "Local active model" else target.providerId
                                                }
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Palette.TextFaint,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (selectedProviderId == "failover") {
                                        Icon(TermFoldIcons.Check, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                    if (providers.isEmpty()) {
                        item {
                            Text(
                                text = "No cloud providers yet. Add one with an API key in the encrypted vault.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextFaint,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                    }
                    filteredProviders.forEach { (provider, models) ->
                        item(key = "provider-${provider.id}") {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    TermFoldIcons.Cloud,
                                    contentDescription = null,
                                    tint = Palette.Blue,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = provider.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Palette.TextDim,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (provider.syncToShell) {
                                    Text(
                                        text = "OpenCode/Pi",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Palette.Purple,
                                    )
                                }
                            }
                        }
                        if (models.isEmpty()) {
                            item(key = "empty-${provider.id}") {
                                Text(
                                    text = if (provider.enabledModels.isEmpty()) {
                                        "No enabled models — manage providers to fetch and tick models."
                                    } else {
                                        "No models match \"$query\"."
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Palette.TextFaint,
                                    modifier = Modifier.padding(start = 21.dp, top = 2.dp, bottom = 4.dp),
                                )
                            }
                        } else {
                            items(models, key = { "${provider.id}-$it" }) { model ->
                                val selected = selectedProviderId == provider.id && selectedModelId == model
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) Palette.AccentSoft else Palette.Card)
                                        .clickable { onSelect(provider.id, model) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = model,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Palette.Text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (selected) {
                                        Icon(TermFoldIcons.Check, null, tint = Palette.Accent, modifier = Modifier.size(16.dp))
                                    } else if (provider.activeModel == model) {
                                        Text("default", style = MaterialTheme.typography.labelSmall, color = Palette.TextFaint)
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PillAction(
                        text = "Manage Providers & Keys",
                        icon = TermFoldIcons.Key,
                        onClick = onManageProviders,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "${providers.size} provider${if (providers.size == 1) "" else "s"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatSettingsDialog(
    initialPresetId: String,
    initialSystemPrompt: String,
    initialTemperature: Float,
    initialMaxTokens: Int,
    initialThinking: Boolean,
    initialAutoContinue: Boolean,
    backendContext: Int,
    estimatedTokens: Int,
    hasSummary: Boolean,
    onCompactNow: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (String, String, Float, Int, Boolean, Boolean) -> Unit,
) {
    val presets = ChatPromptPreset.entries
    var presetId by remember {
        mutableStateOf(ChatPromptPreset.fromId(initialPresetId).id)
    }
    var systemPrompt by remember {
        mutableStateOf(
            initialSystemPrompt.ifBlank {
                ChatPromptPreset.fromId(initialPresetId).let {
                    if (it == ChatPromptPreset.CUSTOM) "" else it.systemPrompt
                }
            },
        )
    }
    var temperature by remember { mutableStateOf(initialTemperature.coerceIn(0f, 2f)) }
    var maxTokens by remember { mutableStateOf(initialMaxTokens.coerceAtLeast(0)) }
    var thinking by remember { mutableStateOf(initialThinking) }
    var autoContinue by remember { mutableStateOf(initialAutoContinue) }
    val autoMax = remember(backendContext) { ChatContextBudget.defaultMaxOutputTokens(backendContext) }
    val tokenOptions = remember(initialMaxTokens) {
        (listOf(0, 512, 1024, 2048, 4096, 8192, 16384) + initialMaxTokens.coerceAtLeast(0))
            .distinct()
            .sorted()
    }
    val preset = ChatPromptPreset.fromId(presetId)
    val autoSelected = maxTokens <= 0

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Palette.CardElevated)
                    .border(1.dp, Palette.Border, RoundedCornerShape(18.dp))
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Chat Settings",
                        style = MaterialTheme.typography.titleMedium,
                        color = Palette.Text,
                        modifier = Modifier.weight(1f),
                    )
                    BareIconButton(TermFoldIcons.Close, "Close chat settings", onDismiss, size = 32, tint = Palette.TextDim)
                }
                Spacer(Modifier.height(6.dp))
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                ) {
                    // ---- Live context meter, rolling summary status and manual compaction.
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Palette.Card)
                            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Context", style = MaterialTheme.typography.labelSmall, color = Palette.TextFaint)
                                Text(
                                    text = ChatContextBudget.formatMeter(
                                        usedTokens = estimatedTokens,
                                        backendContext = backendContext,
                                        auto = autoSelected,
                                    ),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                    color = Palette.Text,
                                )
                                Text(
                                    text = if (hasSummary) {
                                        "Rolling summary active · full transcript kept in Room"
                                    } else {
                                        "History stays verbatim until 75% of the context window fills"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (hasSummary) Palette.Purple else Palette.TextFaint,
                                )
                            }
                            PillAction(
                                text = "Compact now",
                                icon = TermFoldIcons.History,
                                onClick = onCompactNow,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    CompactDropdown(
                        label = "System prompt preset",
                        value = preset.label,
                        options = presets.map { it.label },
                        onSelect = { index ->
                            val chosen = presets.getOrNull(index) ?: return@CompactDropdown
                            if (chosen == ChatPromptPreset.CUSTOM && systemPrompt.isBlank()) {
                                systemPrompt = preset.systemPrompt
                            }
                            presetId = chosen.id
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    if (preset == ChatPromptPreset.CUSTOM) {
                        LabeledInput(
                            label = "Custom system prompt",
                            value = systemPrompt,
                            onValueChange = { systemPrompt = it },
                            placeholder = "You are a helpful assistant that…",
                            singleLine = false,
                            minHeight = 84,
                        )
                    } else {
                        Text(
                            text = preset.systemPrompt,
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextDim,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.Card)
                                .padding(10.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Temperature",
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextFaint,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = String.format(Locale.US, "%.1f", temperature),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                            color = Palette.Text,
                        )
                    }
                    Slider(
                        value = temperature,
                        onValueChange = { temperature = it },
                        valueRange = 0f..2f,
                        steps = 19,
                        colors = SliderDefaults.colors(
                            thumbColor = Palette.Accent,
                            activeTrackColor = Palette.Accent,
                            inactiveTrackColor = Palette.Field,
                        ),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0.2f, 0.7f, 1.0f).forEach { presetTemp ->
                            PillAction(
                                text = String.format(Locale.US, "%.1f", presetTemp),
                                onClick = { temperature = presetTemp },
                                primary = kotlin.math.abs(temperature - presetTemp) < 0.05f,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    CompactDropdown(
                        label = "Max output tokens",
                        value = if (autoSelected) "Auto ($autoMax)" else maxTokens.toString(),
                        options = tokenOptions.map { if (it == 0) "Auto ($autoMax)" else it.toString() },
                        onSelect = { index ->
                            maxTokens = tokenOptions.getOrElse(index) { maxTokens }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Auto adapts to the active backend context ($backendContext tokens): " +
                            "small local windows reserve a smaller reply so history still fits; 16k+ windows open up to 16384.",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Palette.Card)
                            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Auto-continue long replies", style = MaterialTheme.typography.bodyMedium, color = Palette.Text)
                            Text(
                                "When a reply stops with finish_reason=length, continue automatically for up to 3 hops per turn.",
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.TextFaint,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = autoContinue,
                            onCheckedChange = { autoContinue = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Palette.OnAccent,
                                checkedTrackColor = Palette.Accent,
                                uncheckedThumbColor = Palette.TextDim,
                                uncheckedTrackColor = Palette.Field,
                                uncheckedBorderColor = Palette.Border,
                            ),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Palette.Card)
                            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Thinking / reasoning", style = MaterialTheme.typography.bodyMedium, color = Palette.Text)
                            Text(
                                "Enable thinking on local and compatible endpoints. Reasoning always renders in the Thought accordion.",
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.TextFaint,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = thinking,
                            onCheckedChange = { thinking = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Palette.OnAccent,
                                checkedTrackColor = Palette.Accent,
                                uncheckedThumbColor = Palette.TextDim,
                                uncheckedTrackColor = Palette.Field,
                                uncheckedBorderColor = Palette.Border,
                            ),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PillAction(text = "Cancel", onClick = onDismiss)
                    Spacer(Modifier.width(8.dp))
                    PrimaryButton(
                        icon = TermFoldIcons.Save,
                        label = "Save Chat Settings",
                        onClick = {
                            val resolved = if (preset == ChatPromptPreset.CUSTOM) {
                                systemPrompt.trim()
                            } else {
                                preset.systemPrompt
                            }
                            onSave(
                                preset.id,
                                resolved,
                                temperature,
                                maxTokens.coerceAtLeast(0),
                                thinking,
                                autoContinue,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatSummaryDialog(
    initialSummary: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var value by remember(initialSummary) { mutableStateOf(initialSummary) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 640.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Palette.CardElevated)
                    .border(1.dp, Palette.Border, RoundedCornerShape(18.dp))
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        TermFoldIcons.History,
                        contentDescription = null,
                        tint = Palette.Purple,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = "Compacted context summary",
                        style = MaterialTheme.typography.titleMedium,
                        color = Palette.Text,
                        modifier = Modifier.weight(1f),
                    )
                    BareIconButton(TermFoldIcons.Close, "Close summary", onDismiss, size = 32, tint = Palette.TextDim)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Earlier turns were folded into this structured memory. The full transcript stays in the chat; edit the summary if you want to correct details sent to the model.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                )
                Spacer(Modifier.height(8.dp))
                LabeledInput(
                    label = "Summary (Goal / Decisions / Code / Completed / Next steps)",
                    value = value,
                    onValueChange = { value = it },
                    placeholder = "## Goal / Task…",
                    singleLine = false,
                    minHeight = 280,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PillAction(text = "Cancel", onClick = onDismiss)
                    Spacer(Modifier.width(8.dp))
                    PrimaryButton(
                        icon = TermFoldIcons.Save,
                        label = "Save Summary",
                        onClick = { if (value.isNotBlank()) onSave(value) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatRenameDialog(
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.CardElevated,
        title = { Text("Rename chat", color = Palette.Text, style = MaterialTheme.typography.titleMedium) },
        text = {
            LabeledInput(
                label = "Chat name",
                value = value,
                onValueChange = { value = it },
                placeholder = "Chat title",
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }, enabled = value.isNotBlank()) {
                Text("Rename", color = if (value.isNotBlank()) Palette.Accent else Palette.TextFaint, style = MaterialTheme.typography.labelLarge)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Palette.TextDim, style = MaterialTheme.typography.labelLarge)
            }
        },
    )
}

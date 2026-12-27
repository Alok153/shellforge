package com.termfold.app.ui.screens

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.llm.EngineStatus
import com.termfold.app.llm.LocalLlmClient
import com.termfold.app.llm.LocalLlmStateStore
import com.termfold.app.llm.LocalModelStatusIndicator
import com.termfold.app.llm.LocalModelStatusVisual
import com.termfold.app.llm.LocalModelStore
import com.termfold.app.llm.PreflightGuard
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class TerminalLocalSnapshot(
    val status: EngineStatus = EngineStatus(),
    val localModeOn: Boolean = false,
    val serviceAlive: Boolean = false,
    val lastModelName: String? = null,
    val lastBackend: String? = null,
    val lastContextSize: Int = 0,
)

/**
 * Compact Local Model status key in the terminal extra-keys bar (left of the Up arrow).
 * Bound to the isolated `:local_llm` status/marker files and exposes a 1-tap bottom sheet for
 * Load/Reload, Unload and jumping to Local Models without leaving the terminal.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalModelStatusKey(
    height: Dp,
    wide: Boolean,
    onOpenLocalModels: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    // Bound directly to the exact same live LocalLlmState flow as the Local Models ACTIVE MODEL card.
    val sharedState by LocalLlmStateStore.state.collectAsStateWithLifecycle()
    val snapshot = TerminalLocalSnapshot(
        status = sharedState.effectiveStatus,
        localModeOn = sharedState.localModeOn,
        serviceAlive = sharedState.serviceAlive || sharedState.healthConfirmed,
        lastModelName = sharedState.lastModelName,
        lastBackend = sharedState.lastBackend,
        lastContextSize = sharedState.lastContextSize,
    )
    var showSheet by remember { mutableStateOf(false) }
    var actionBusy by remember { mutableStateOf(false) }

    LaunchedEffect(app) {
        while (isActive) {
            LocalLlmStateStore.refresh(app)
            delay(1200)
        }
    }

    val visual = LocalModelStatusIndicator.visual(
        status = snapshot.status,
        localModeOn = snapshot.localModeOn,
        serviceAlive = snapshot.serviceAlive,
    )
    val dotColor = when (visual) {
        LocalModelStatusVisual.RUNNING -> Palette.Green
        LocalModelStatusVisual.CLI_OFF -> Palette.Yellow
        LocalModelStatusVisual.LOADING -> Palette.Yellow
        LocalModelStatusVisual.ERROR -> Palette.Pink
        LocalModelStatusVisual.IDLE -> Palette.TextFaint
    }
    val dotAlpha = if (visual == LocalModelStatusVisual.LOADING) {
        val transition = rememberInfiniteTransition(label = "localModelStatusPulse")
        val value by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
            label = "localModelStatusDotAlpha",
        )
        value
    } else {
        1f
    }
    val statusLabel = statusLabelFor(
        snapshot.status,
        snapshot.localModeOn,
        snapshot.serviceAlive,
    )
    val description = stringResource(R.string.terminal_local_status_desc, statusLabel)

    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(if (wide) 11.dp else 9.dp))
            .background(Palette.Card)
            .clickable { showSheet = true }
            .semantics { contentDescription = description }
            .padding(horizontal = if (wide) 5.dp else 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Outlined.AutoAwesome,
                contentDescription = null,
                tint = if (visual == LocalModelStatusVisual.IDLE) Palette.TextFaint else dotColor,
                modifier = Modifier.size(if (wide) 18.dp else 16.dp),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 0.dp, end = 0.dp)
                    .size(if (wide) 7.dp else 6.dp)
                    .clip(CircleShape)
                    .background(dotColor.copy(alpha = dotAlpha)),
            )
        }
    }

    if (showSheet) {
        val status = snapshot.status
        val modelName = status.modelName
            ?: status.modelId
            ?: snapshot.lastModelName
            ?: stringResource(R.string.terminal_local_status_no_model)
        val backendRaw = status.backend ?: snapshot.lastBackend
        val backend = LocalModelStatusIndicator.backendShortLabel(backendRaw)
        val ctx = status.contextSize.takeIf { it > 0 } ?: snapshot.lastContextSize
        val rss = PreflightGuard.formatRssLabel(status.rssMb)
        val hasLast = snapshot.lastModelName != null || status.modelId != null
        val reloadLabel = if (status.isLoaded) {
            stringResource(R.string.terminal_local_status_reload)
        } else {
            stringResource(R.string.terminal_local_status_load)
        }
        ModalBottomSheet(onDismissRequest = { if (!actionBusy) showSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .padding(bottom = 24.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        tint = dotColor,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = modelName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = Palette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(dotColor.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = dotColor,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SheetMetric(
                        label = stringResource(R.string.terminal_local_status_backend),
                        value = backend,
                        modifier = Modifier.weight(1f),
                    )
                    SheetMetric(
                        label = stringResource(R.string.terminal_local_status_context),
                        value = if (ctx > 0) ctx.toString() else "—",
                        modifier = Modifier.weight(1f),
                    )
                    SheetMetric(
                        label = stringResource(R.string.terminal_local_status_rss),
                        value = rss,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SheetAction(
                        label = reloadLabel,
                        enabled = hasLast && !actionBusy,
                        primary = true,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            actionBusy = true
                            scope.launch {
                                LocalLlmClient.reloadLast(app)
                                runCatching { LocalLlmStateStore.refresh(app) }
                                actionBusy = false
                                showSheet = false
                            }
                        },
                    )
                    if (visual == LocalModelStatusVisual.CLI_OFF) {
                        SheetAction(
                            label = stringResource(R.string.terminal_local_status_turn_on),
                            enabled = !actionBusy,
                            primary = true,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                actionBusy = true
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        val models = LocalModelStore(app).list()
                                        val server = LocalModelStore.readServerConfig(app)
                                        com.termfold.app.llm.LocalWiring.enable(app, models, status, server)
                                    }
                                    runCatching { LocalLlmStateStore.refresh(app) }
                                    actionBusy = false
                                    showSheet = false
                                }
                            },
                        )
                    }
                    SheetAction(
                        label = stringResource(R.string.terminal_local_status_unload),
                        enabled = !actionBusy && (status.isLoaded || status.isBusy || snapshot.localModeOn),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            actionBusy = true
                            scope.launch {
                                LocalLlmClient.unloadModel(app)
                                runCatching { LocalLlmStateStore.refresh(app) }
                                actionBusy = false
                                showSheet = false
                            }
                        },
                    )
                    SheetAction(
                        label = stringResource(R.string.terminal_local_status_open),
                        enabled = !actionBusy,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            showSheet = false
                            onOpenLocalModels()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun statusLabelFor(
    status: EngineStatus,
    localModeOn: Boolean,
    serviceAlive: Boolean,
): String = when (
    LocalModelStatusIndicator.statusLabel(status, localModeOn, serviceAlive)
) {
    "Loaded" -> stringResource(R.string.terminal_local_status_loaded)
    "Loaded · CLI OFF" -> stringResource(R.string.terminal_local_status_cli_off)
    "Running" -> stringResource(R.string.terminal_local_status_running)
    "Loading" -> stringResource(R.string.terminal_local_status_loading)
    "Error" -> stringResource(R.string.terminal_local_status_error)
    "Stopped" -> stringResource(R.string.terminal_local_status_stopped)
    else -> stringResource(R.string.terminal_local_status_unloaded)
}

@Composable
private fun SheetMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.Card)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.5.sp),
            color = Palette.TextFaint,
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 11.sp),
            color = Palette.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SheetAction(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val background: Color = when {
        !enabled -> Palette.Card.copy(alpha = 0.5f)
        primary -> Palette.Accent
        else -> Palette.Card
    }
    val textColor = when {
        !enabled -> Palette.TextFaint
        primary -> Palette.OnAccent
        else -> Palette.Text
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(background)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

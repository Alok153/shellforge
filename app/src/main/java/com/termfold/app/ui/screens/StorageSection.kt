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
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.termfold.app.core.CacheKind
import com.termfold.app.core.GradleCaches
import com.termfold.app.core.SizeBreakdown
import com.termfold.app.core.SizeCategory
import com.termfold.app.core.SizeEntry
import com.termfold.app.core.StorageBreakdown
import com.termfold.app.shell.ShellPaths
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Motion
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > Linux environment > Size on disk.
 *
 * The measurement walks the app's Debian rootfs directly on `Dispatchers.IO`; no shell is started.
 * The result is cached by [StorageBreakdown] for a few minutes, and Refresh forces a new walk.
 */
@Composable
fun StorageAccordion(
    reloadKey: Int = 0,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val rootfs = remember { ShellPaths.rootfsDir(context) }
    val scope = rememberCoroutineScope()
    var breakdown by remember { mutableStateOf<SizeBreakdown?>(null) }
    var measuring by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var openCategory by remember { mutableStateOf<String?>(null) }
    var confirmClean by remember { mutableStateOf<CacheKind?>(null) }
    var cleaning by remember { mutableStateOf<CacheKind?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var cleanBytes by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(refreshKey, reloadKey) {
        measuring = true
        error = null
        val result = withContext(Dispatchers.IO) {
            runCatching { StorageBreakdown.measure(rootfs, force = refreshKey > 0 || reloadKey > 0) }
        }
        result.onSuccess { breakdown = it }.onFailure { error = it.message ?: it.javaClass.simpleName }
        measuring = false
    }

    LaunchedEffect(confirmClean) {
        cleanBytes = null
        val kind = confirmClean ?: return@LaunchedEffect
        cleanBytes = withContext(Dispatchers.IO) {
            runCatching { StorageBreakdown.clearableBytes(kind, rootfs) }.getOrDefault(0L)
        }
    }

    fun clean(kind: CacheKind) {
        if (cleaning != null) return
        cleaning = kind
        message = null
        scope.launch {
            val freed = withContext(Dispatchers.IO) { StorageBreakdown.clean(kind, rootfs) }
            val fresh = withContext(Dispatchers.IO) {
                runCatching { StorageBreakdown.measure(rootfs, force = true) }.getOrNull()
            }
            if (fresh != null) breakdown = fresh
            cleaning = null
            message = if (freed > 0) {
                context.getString(R.string.storage_cleaned, humanSize(freed))
            } else {
                context.getString(R.string.storage_nothing_to_clean)
            }
        }
    }

    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { onExpandedChange(!expanded) }
                .padding(vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.shell_size_label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextDim,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = when {
                        error != null -> stringResource(R.string.storage_measure_failed, error.orEmpty())
                        breakdown != null -> humanSize(breakdown!!.total)
                        measuring -> stringResource(R.string.storage_measuring)
                        else -> stringResource(R.string.shell_size_calculating)
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    color = if (error != null) Palette.Pink else Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (measuring) {
                CircularProgressIndicator(
                    Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = Palette.Accent,
                )
                Spacer(Modifier.width(10.dp))
            }
            val rotation by animateFloatAsState(if (expanded) 180f else 0f, Motion.quick(), label = "storageChevron")
            Icon(
                TermFoldIcons.ChevronDown,
                contentDescription = stringResource(if (expanded) R.string.storage_collapse else R.string.storage_expand),
                tint = Palette.TextFaint,
                modifier = Modifier.size(18.dp).rotate(rotation),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(Motion.standard()) + expandVertically(Motion.standard()),
            exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
        ) {
            Column(Modifier.fillMaxWidth()) {
                Spacer(Modifier.height(4.dp))
                val current = breakdown
                if (current == null) {
                    if (measuring) {
                        Text(
                            stringResource(R.string.storage_measuring),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextFaint,
                            modifier = Modifier.padding(vertical = 10.dp),
                        )
                    }
                } else {
                    current.categories.forEach { category ->
                        CategoryRow(
                            category = category,
                            total = current.total,
                            open = openCategory == category.id,
                            onToggle = {
                                openCategory = if (openCategory == category.id) null else category.id
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.storage_clean_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(8.dp))
                    ActionRow(
                        items = listOf(
                            stringResource(R.string.storage_clean_gradle) to { confirmClean = CacheKind.GRADLE },
                            stringResource(R.string.storage_clean_npm) to { confirmClean = CacheKind.NPM },
                            stringResource(R.string.storage_clean_temp) to { confirmClean = CacheKind.TEMP },
                        ),
                    )
                    Spacer(Modifier.height(10.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(4.dp))
                    GradleProjectCacheRow(rootfs)
                    if (cleaning != null) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp, color = Palette.Accent)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.storage_clean) + "…",
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                            )
                        }
                    }
                    message?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Green)
                    }
                }
                Spacer(Modifier.height(6.dp))
                ActionRow(
                    items = listOf(
                        stringResource(R.string.storage_refresh) to {
                            message = null
                            refreshKey++
                        },
                    ),
                )
                Spacer(Modifier.height(2.dp))
            }
        }
    }

    confirmClean?.let { kind ->
        val label = cacheLabel(kind)
        val bytes = cleanBytes
        ConfirmDialog(
            title = stringResource(R.string.storage_clean_title, label),
            body = when {
                bytes == null -> stringResource(R.string.storage_measuring)
                bytes > 0 -> stringResource(R.string.storage_clean_body, humanSize(bytes))
                else -> stringResource(R.string.storage_nothing_to_clean)
            },
            confirmLabel = stringResource(R.string.storage_clean),
            onConfirm = { clean(kind) },
            onDismiss = { confirmClean = null },
        )
    }
}

/**
 * Optional shell helper: `gradle` gets a per-project `--project-cache-dir` under
 * `~/.cache/gradle-projects`. It is off by default so a user's own aliases keep working.
 */
@Composable
private fun GradleProjectCacheRow(rootfs: File) {
    val scope = rememberCoroutineScope()
    var enabled by remember(rootfs) { mutableStateOf(GradleCaches.isCentralized(rootfs)) }
    var busy by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.storage_gradle_cache_title),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Text,
            )
            Text(
                text = stringResource(R.string.storage_gradle_cache_hint),
                style = MaterialTheme.typography.labelSmall,
                color = Palette.TextFaint,
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = enabled,
            enabled = !busy,
            onCheckedChange = { value ->
                if (busy) return@Switch
                busy = true
                enabled = value
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { GradleCaches.setCentralized(rootfs, value) }
                    }
                    enabled = GradleCaches.isCentralized(rootfs)
                    busy = false
                }
            },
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

@Composable
private fun CategoryRow(
    category: SizeCategory,
    total: Long,
    open: Boolean,
    onToggle: () -> Unit,
) {
    val expandable = category.entries.isNotEmpty()
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = expandable, onClick = onToggle)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = categoryLabel(category.id),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Text,
                )
                if (category.id == StorageBreakdown.PROJECTS && expandable) {
                    Text(
                        text = stringResource(R.string.storage_projects_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }
            Text(
                text = humanSize(category.bytes),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                color = Palette.TextDim,
            )
            if (expandable) {
                Spacer(Modifier.width(4.dp))
                val rotation by animateFloatAsState(if (open) 180f else 0f, Motion.quick(), label = "categoryChevron")
                Icon(
                    TermFoldIcons.ChevronDown,
                    contentDescription = null,
                    tint = Palette.TextFaint,
                    modifier = Modifier.size(14.dp).rotate(rotation),
                )
            } else {
                Spacer(Modifier.width(18.dp))
            }
        }
        SizeBar(
            fraction = if (total > 0) category.bytes.toFloat() / total else 0f,
            color = categoryColor(category.id),
        )
        AnimatedVisibility(
            visible = open && expandable,
            enter = fadeIn(Motion.quick()) + expandVertically(Motion.quick()),
            exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                category.entries.forEach { entry -> EntryRow(entry) }
            }
        }
    }
}

/** A thin bar showing one category's share of the whole environment. */
@Composable
private fun SizeBar(fraction: Float, color: androidx.compose.ui.graphics.Color) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = Motion.standard(),
        label = "sizeBar",
    )
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp)
            .height(5.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Palette.Field),
    ) {
        Box(
            Modifier
                .fillMaxWidth(animated)
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(color),
        )
    }
}

private fun categoryColor(id: String): androidx.compose.ui.graphics.Color = when (id) {
    StorageBreakdown.PROJECTS -> Palette.Accent
    StorageBreakdown.CACHES -> Palette.Yellow
    StorageBreakdown.SDK -> Palette.Blue
    StorageBreakdown.AGENTS -> Palette.Purple
    else -> Palette.TextFaint
}

@Composable
private fun EntryRow(entry: SizeEntry) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                color = Palette.TextDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.guestPath.isNotBlank()) {
                Text(
                    entry.guestPath,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            humanSize(entry.bytes),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
            color = Palette.TextFaint,
        )
    }
}

@Composable
private fun categoryLabel(id: String): String = stringResource(
    when (id) {
        StorageBreakdown.PROJECTS -> R.string.storage_projects
        StorageBreakdown.CACHES -> R.string.storage_caches
        StorageBreakdown.SDK -> R.string.storage_sdk
        StorageBreakdown.AGENTS -> R.string.storage_agents
        else -> R.string.storage_base
    },
)

@Composable
private fun cacheLabel(kind: CacheKind): String = stringResource(
    when (kind) {
        CacheKind.GRADLE -> R.string.storage_clean_gradle
        CacheKind.NPM -> R.string.storage_clean_npm
        CacheKind.TEMP -> R.string.storage_clean_temp
    },
)

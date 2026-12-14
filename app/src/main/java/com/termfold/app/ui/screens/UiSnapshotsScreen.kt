package com.termfold.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.termfold.app.R
import com.termfold.app.androidtest.UiSnapshot
import com.termfold.app.androidtest.UiSnapshots
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * The UI Snapshots gallery, opened from Files or from the preview's start page.
 *
 * The newest render and a second chosen one sit side by side, each independently pinch-zoomable.
 * Every card shows the test name (the PNG's file name), project, and timestamp, so a screenshot
 * stays meaningful once it is out of its build directory.
 */
@Composable
internal fun UiSnapshotsScreen(
    projectGuest: String?,
    onClose: () -> Unit,
    wide: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var snapshots by remember(projectGuest) { mutableStateOf<List<UiSnapshot>>(emptyList()) }

    LaunchedEffect(projectGuest, refresh) {
        loading = true
        snapshots = withContext(Dispatchers.IO) {
            runCatching { UiSnapshots.scan(context, projectGuest) }.getOrDefault(emptyList())
        }
        loading = false
    }

    BackHandler { onClose() }

    val edge = if (wide) 30.dp else 14.dp
    val shown = snapshots
    var rightIndex by remember(projectGuest, shown.size) {
        mutableIntStateOf(if (shown.size > 1) 1 else 0)
    }
    val newest = shown.firstOrNull()
    val compared = shown.getOrNull(rightIndex.coerceIn(0, (shown.size - 1).coerceAtLeast(0)))
    val compareShot = if (shown.size > 1) compared?.takeIf { it.file != newest?.file } else null

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Palette.Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BareIconButton(
                icon = TermFoldIcons.Close,
                contentDescription = stringResource(R.string.action_close),
                onClick = onClose,
            )
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.snapshots_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(
                        projectGuest?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.snapshots_all_projects),
                        if (shown.isNotEmpty()) stringResource(R.string.snapshots_count, shown.size) else null,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BareIconButton(
                icon = TermFoldIcons.Refresh,
                contentDescription = stringResource(R.string.snapshots_refresh),
                onClick = { refresh++ },
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.BorderSoft))

        when {
            loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Palette.Accent)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.snapshots_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextFaint,
                    )
                }
            }

            newest == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.padding(horizontal = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        TermFoldIcons.Image,
                        contentDescription = null,
                        tint = Palette.TextFaint,
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.snapshots_empty_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = Palette.Text,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.snapshots_empty_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        stringResource(R.string.snapshots_command),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 11.sp),
                        color = Palette.TextFaint,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Palette.Card)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }
            }

            else -> {
                Row(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = edge, end = edge, top = 10.dp, bottom = 6.dp),
                ) {
                    SnapshotPane(
                        snapshot = newest,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    if (compareShot != null) {
                        Box(
                            Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .padding(vertical = 8.dp)
                                .background(Palette.BorderSoft),
                        )
                        SnapshotPane(
                            snapshot = compareShot,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
                Text(
                    stringResource(
                        if (compareShot != null) R.string.snapshots_compare_hint
                        else R.string.snapshots_pinch,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    modifier = Modifier.padding(horizontal = edge),
                )
                if (shown.size > 1) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth().height(82.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(start = edge, end = edge, top = 8.dp, bottom = 8.dp),
                    ) {
                        itemsIndexed(shown, key = { _, shot -> shot.file.absolutePath }) { index, shot ->
                            val selected = index == rightIndex
                            Box(
                                Modifier
                                    .height(64.dp)
                                    .width(94.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Palette.Card)
                                    .border(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) Palette.Accent else Palette.BorderSoft,
                                        shape = RoundedCornerShape(10.dp),
                                    )
                                    .clickable { rightIndex = index },
                            ) {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        .data(shot.file)
                                        .crossfade(false)
                                        .memoryCacheKey("${shot.file.absolutePath}:${shot.modified}:${shot.size}")
                                        .diskCacheKey("${shot.file.absolutePath}:${shot.modified}:${shot.size}")
                                        .build(),
                                    contentDescription = shot.testName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SnapshotPane(snapshot: UiSnapshot, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var scale by remember(snapshot.file) { mutableFloatStateOf(1f) }
    var offset by remember(snapshot.file) { mutableStateOf(Offset.Zero) }
    val time = remember(snapshot.modified) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(snapshot.modified))
    }
    val sandbox = snapshot.source == "sandbox"
    val source = stringResource(
        if (sandbox) R.string.snapshots_source_sandbox else R.string.snapshots_source_unit,
    )

    Column(modifier.padding(horizontal = 5.dp)) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.Card)
                .pointerInput(snapshot.file) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val next = (scale * zoom).coerceIn(1f, 8f)
                        scale = next
                        offset = if (next <= 1.01f) Offset.Zero else offset + pan
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(snapshot.file)
                    .crossfade(false)
                    .memoryCacheKey("${snapshot.file.absolutePath}:${snapshot.modified}:${snapshot.size}")
                    .diskCacheKey("${snapshot.file.absolutePath}:${snapshot.modified}:${snapshot.size}")
                    .build(),
                contentDescription = snapshot.testName,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(6.dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
            if (scale > 1.05f) {
                Text(
                    text = "%.1f×".format(scale),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.Text,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Palette.Bg.copy(alpha = 0.78f))
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                source,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = if (sandbox) Palette.Accent else Palette.Yellow,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        (if (sandbox) Palette.Accent else Palette.Yellow).copy(alpha = 0.12f),
                    )
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                snapshot.testName,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            "$time · ${snapshot.project} · ${formatSize(snapshot.size)}",
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextFaint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

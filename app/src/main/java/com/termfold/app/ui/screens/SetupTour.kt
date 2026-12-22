package com.termfold.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.termfold.app.R
import com.termfold.app.ui.components.BrandMark
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons

private val lessons = listOf(
    R.string.tour_welcome to R.string.tour_welcome_body,
    R.string.tour_shell to R.string.tour_shell_body,
    R.string.tour_tiles to R.string.tour_tiles_body,
    R.string.tour_agent to R.string.tour_agent_body,
    R.string.tour_browser to R.string.tour_browser_body,
)

/** The five-step ShellForge tour, also replayable from Settings. */
@Composable
internal fun SetupTour(onFinish: (createProject: Boolean) -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    val last = page == lessons.lastIndex
    Dialog(
        onDismissRequest = { if (page > 0) page-- else onFinish(false) },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).widthIn(max = 570.dp)
            .fillMaxWidth().padding(16.dp).background(Palette.Bg).border(1.dp, Palette.Border).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrandMark(36.dp)
                Spacer(Modifier.weight(1f))
                Text("${page + 1} / ${lessons.size}", color = Palette.TextDim, fontFamily = Mono)
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                lessons.indices.forEach { i ->
                    Box(Modifier.weight(1f).height(2.dp).background(if (i <= page) Palette.Accent else Palette.Border))
                }
            }
            key(page) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Text(stringResource(lessons[page].first), style = MaterialTheme.typography.titleLarge, color = Palette.Text)
                    Text(stringResource(lessons[page].second), Modifier.padding(vertical = 16.dp),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
                    if (page == 0) ThemePicker()
                    val command = when (page) {
                        1 -> "pwd   &&   ls -la"
                        2 -> "1    2    3    +"
                        3 -> "/new"
                        4 -> "termfold-browser open 5173"
                        else -> null
                    }
                    if (command != null) Text(command, Modifier.fillMaxWidth().background(Palette.AccentSoft).padding(12.dp),
                        fontFamily = Mono, color = Palette.Accent)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                if (page > 0) IconButton(onClick = { page-- }) {
                    Icon(TermFoldIcons.Back, stringResource(R.string.cd_back), tint = Palette.Text)
                }
                TextButton(onClick = { onFinish(false) }) {
                    Text(stringResource(if (last) R.string.tour_done else R.string.tour_skip), color = Palette.TextDim)
                }
                Spacer(Modifier.weight(1f))
                Button(onClick = { if (last) onFinish(true) else page++ }, shape = androidx.compose.ui.graphics.RectangleShape) {
                    Text(stringResource(if (last) R.string.project_new else R.string.tour_next))
                }
            }
        }
    }
}

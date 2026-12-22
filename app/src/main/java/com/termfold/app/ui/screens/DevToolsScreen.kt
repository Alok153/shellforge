package com.termfold.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.termfold.app.adb.AdbController
import com.termfold.app.crash.AndroidTestBridge
import com.termfold.app.shell.DebianMirror
import com.termfold.app.shell.ShellPaths
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private enum class PillTone { READY, OFF, EXPERIMENTAL }

private data class DevToolsSnapshot(
    val node: String = "",
    val python: Boolean = false,
    val git: Boolean = false,
    val mirror: String = DebianMirror.DEFAULT,
    val adbInstalled: Boolean? = null,
    val androidBridge: Boolean = false,
    val sandboxLib: Boolean = false,
    val sandboxRunning: Boolean = false,
)

private data class HubRowData(
    val title: String,
    val detail: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val pill: String,
    val tone: PillTone,
    val onClick: (() -> Unit)? = null,
)

/**
 * Dev tools & MCP hub: the runtime, package mirror and the four loopback MCP servers ShellForge
 * exposes to agents, each with a live status pill.
 */
@Composable
internal fun DevToolsScreen(
    shellReady: Boolean,
    onBack: () -> Unit,
    onOpenAdb: () -> Unit,
    onOpenAndroidTesting: () -> Unit,
    onOpenSandbox: () -> Unit,
    wide: Boolean = false,
) {
    val context = LocalContext.current
    val snapshot by produceState(DevToolsSnapshot(), shellReady) {
        value = withContext(Dispatchers.IO) {
            val rootfs = ShellPaths.rootfsDir(context)
            val libDir = File(context.applicationInfo.nativeLibraryDir)
            val node = runCatching {
                File(rootfs, "opt/node/.termfold-version").takeIf { it.isFile }?.readText()?.trim().orEmpty()
            }.getOrDefault("")
            DevToolsSnapshot(
                node = node,
                python = File(rootfs, "usr/bin/python3").exists(),
                git = File(rootfs, "usr/bin/git").exists(),
                mirror = runCatching { DebianMirror.current(context) }.getOrDefault(DebianMirror.DEFAULT),
                adbInstalled = runCatching { AdbController.load(context).installed }.getOrNull(),
                androidBridge = runCatching { AndroidTestBridge.isEnabled(context) }.getOrDefault(false),
                sandboxLib = File(libDir, "libshellforge_sandbox.so").isFile,
                sandboxRunning = runCatching { com.termfold.app.sandbox.SandboxRuntime.activeSlot() != null }
                    .getOrDefault(false),
            )
        }
    }
    val edge = if (wide) 30.dp else 16.dp
    SettingsSubScreen(title = "Dev Tools & MCP", onBack = onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = edge, end = edge, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { HubSectionLabel("Runtime") }
            item {
                HubRow(
                    HubRowData(
                        title = "Debian shell",
                        detail = if (shellReady) "PRoot rootfs ready" else "Preparing environment",
                        icon = TermFoldIcons.Terminal,
                        pill = if (shellReady) "Ready" else "Preparing",
                        tone = if (shellReady) PillTone.READY else PillTone.EXPERIMENTAL,
                    ),
                )
            }
            item {
                HubRow(
                    HubRowData(
                        title = "Node.js",
                        detail = snapshot.node.ifBlank { "Installed by first-run setup" },
                        icon = TermFoldIcons.Console,
                        pill = if (snapshot.node.isNotBlank()) "Ready" else "Not installed",
                        tone = if (snapshot.node.isNotBlank()) PillTone.READY else PillTone.OFF,
                    ),
                )
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HubRow(
                        HubRowData(
                            title = "Python",
                            detail = "python3",
                            icon = TermFoldIcons.Terminal,
                            pill = if (snapshot.python) "Ready" else "Missing",
                            tone = if (snapshot.python) PillTone.READY else PillTone.OFF,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    HubRow(
                        HubRowData(
                            title = "Git",
                            detail = "git CLI",
                            icon = TermFoldIcons.GitBranch,
                            pill = if (snapshot.git) "Ready" else "Missing",
                            tone = if (snapshot.git) PillTone.READY else PillTone.OFF,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            item {
                HubRow(
                    HubRowData(
                        title = "Debian mirror",
                        detail = snapshot.mirror,
                        icon = TermFoldIcons.Cloud,
                        pill = if (snapshot.mirror == DebianMirror.DEFAULT) "Default" else "Custom",
                        tone = PillTone.READY,
                    ),
                )
            }

            item { HubSectionLabel("MCP servers") }
            item {
                HubRow(
                    HubRowData(
                        title = "Preview Browser",
                        detail = "termfold-browser mcp · open, snapshot, click",
                        icon = TermFoldIcons.Globe,
                        pill = if (shellReady) "Ready" else "Preparing",
                        tone = if (shellReady) PillTone.READY else PillTone.EXPERIMENTAL,
                    ),
                )
            }
            item {
                HubRow(
                    HubRowData(
                        title = "Wireless ADB",
                        detail = "shellforge-adb mcp · pair, install, screenshot",
                        icon = TermFoldIcons.DevicePhone,
                        pill = if (snapshot.adbInstalled == true) "Ready" else "Not installed",
                        tone = if (snapshot.adbInstalled == true) PillTone.READY else PillTone.OFF,
                        onClick = onOpenAdb,
                    ),
                )
            }
            item {
                HubRow(
                    HubRowData(
                        title = "Android Testing",
                        detail = "shellforge-android-test mcp · UI snapshots, bridge",
                        icon = TermFoldIcons.Camera,
                        pill = if (snapshot.androidBridge) "On" else "Off",
                        tone = if (snapshot.androidBridge) PillTone.READY else PillTone.EXPERIMENTAL,
                        onClick = onOpenAndroidTesting,
                    ),
                )
            }
            item {
                HubRow(
                    HubRowData(
                        title = "APK Sandbox",
                        detail = if (snapshot.sandboxRunning) "A slot is running" else "Isolated preview slots P0/P1",
                        icon = TermFoldIcons.Shield,
                        pill = when {
                            snapshot.sandboxRunning -> "Running"
                            snapshot.sandboxLib -> "Ready"
                            else -> "Preview"
                        },
                        tone = if (snapshot.sandboxLib) PillTone.READY else PillTone.EXPERIMENTAL,
                        onClick = onOpenSandbox,
                    ),
                )
            }
            item { HubSectionLabel("Agents & skills") }
            item {
                HubRow(
                    HubRowData(
                        title = "Agent integrations",
                        detail = "Skills, default sessions and Free AI Hub moved to the command drawer",
                        icon = TermFoldIcons.Sparkle,
                        pill = "Drawer",
                        tone = PillTone.EXPERIMENTAL,
                    ),
                )
            }
        }
    }
}

@Composable
private fun HubSectionLabel(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp),
        color = Palette.TextFaint,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun HubRow(data: HubRowData, modifier: Modifier = Modifier) {
    val clickable = data.onClick
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .then(if (clickable != null) Modifier.clickable(onClick = clickable) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(data.icon, null, tint = Palette.Accent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = data.title,
                color = Palette.Text,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                text = data.detail,
                color = Palette.TextFaint,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 2,
            )
        }
        Spacer(Modifier.width(8.dp))
        StatusPill(data.pill, data.tone)
        if (clickable != null) {
            Spacer(Modifier.width(4.dp))
            Icon(
                TermFoldIcons.ChevronRight,
                null,
                tint = Palette.TextFaint,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun StatusPill(text: String, tone: PillTone) {
    val (bg, fg) = when (tone) {
        PillTone.READY -> Palette.AccentSoft to Palette.Accent
        PillTone.OFF -> Palette.Field to Palette.TextFaint
        PillTone.EXPERIMENTAL -> Palette.Field to Palette.TextDim
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
    }
}

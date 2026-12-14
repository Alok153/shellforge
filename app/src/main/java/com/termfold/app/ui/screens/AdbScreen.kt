package com.termfold.app.ui.screens

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.adb.AdbController
import com.termfold.app.adb.AdbDiscovery
import com.termfold.app.adb.AdbMode
import com.termfold.app.adb.AdbOutcome
import com.termfold.app.adb.AdbService
import com.termfold.app.adb.AdbUiState
import com.termfold.app.notify.Notifier
import com.termfold.app.shell.ShellPaths
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.launch

/**
 * Wireless ADB for a test phone: pair over Wi-Fi or the hotspot, connect, see the model and
 * Android version, and disconnect. In localhost mode the same phone is the device, so the screen
 * can also open Android's Wireless debugging page and float itself as a bubble while the user
 * reads the port and pairing code from the system screen.
 */
@Composable
internal fun AdbScreen(
    uiState: SettingsUiState,
    onBack: () -> Unit,
    wide: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val adb = uiState.adb
    val pairHost = stringResource(R.string.adb_pair_address_hint)
    val connectHost = stringResource(R.string.adb_connect_address_hint)
    val invalidAddress = stringResource(R.string.adb_invalid_address)
    val invalidCode = stringResource(R.string.adb_invalid_code)
    val ready = remember { ShellPaths.isReady(context) }

    var pairAddress by rememberSaveable { mutableStateOf("") }
    var pairCode by rememberSaveable { mutableStateOf("") }
    var connectAddress by rememberSaveable { mutableStateOf("") }
    var confirmDevOff by remember { mutableStateOf(false) }
    var devOffSerial by remember { mutableStateOf("") }

    fun update(block: (AdbUiState) -> AdbUiState) {
        uiState.adb = block(uiState.adb)
    }

    fun run(startMessage: String, block: suspend () -> AdbOutcome) {
        if (uiState.adb.busy) return
        update { it.copy(busy = true, status = startMessage, error = "") }
        scope.launch {
            val result = runCatching { block() }.getOrElse {
                AdbOutcome(false, it.message ?: "ADB command failed.", installed = AdbController.isInstalled(context))
            }
            update {
                it.copy(
                    busy = false,
                    installed = result.installed,
                    devices = result.devices ?: it.devices,
                    status = if (result.ok) result.message else "",
                    error = if (result.ok) "" else result.message,
                )
            }
        }
    }

    fun addressFor(input: String): String? {
        val value = input.trim()
        if (uiState.adb.mode == AdbMode.Remote && value.matches(Regex("^\\d{1,5}$"))) return null
        val normalized = AdbController.normalizeAddress(value) ?: return null
        return if (uiState.adb.mode == AdbMode.Localhost) {
            val port = normalized.substringAfterLast(':').toIntOrNull() ?: return null
            "localhost:$port"
        } else {
            normalized
        }
    }

    LaunchedEffect(Unit) {
        val saved = AdbController.load(context)
        update {
            it.copy(
                mode = saved.mode,
                lastAddress = saved.lastAddress,
                installed = saved.installed,
                discovered = it.discovered,
            )
        }
        if (connectAddress.isBlank()) connectAddress = saved.lastAddress
        if (!ready) {
            update { it.copy(error = context.getString(R.string.adb_shell_not_ready)) }
            return@LaunchedEffect
        }
        val snapshot = AdbController.status(context)
        update {
            it.copy(
                installed = snapshot.installed,
                devices = snapshot.devices,
                error = snapshot.error,
            )
        }
    }

    val discovery = remember {
        AdbDiscovery(context) { services, scanning ->
            update { it.copy(discovered = services, scanning = scanning) }
        }
    }
    DisposableEffect(Unit) {
        discovery.start()
        onDispose { discovery.stop() }
    }

    fun useService(service: AdbService) {
        val localhost = uiState.adb.mode == AdbMode.Localhost
        val address = if (localhost) service.port.toString() else service.address
        if (service.pairing) {
            pairAddress = address
            update { it.copy(status = context.getString(R.string.adb_service_selected_pair), error = "") }
        } else {
            connectAddress = address
            update { it.copy(status = context.getString(R.string.adb_service_selected_connect), error = "") }
        }
    }

    fun openDeveloperSettings() {
        val intent = runCatching {
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        }.getOrDefault(Intent(Settings.ACTION_SETTINGS)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { update { it.copy(error = it.error.ifBlank { "Android's settings app is not available." }) } }
    }

    fun floatAsBubble() {
        if (!Notifier.canNotify(context) || !Notifier.bubblesAllowed(context)) {
            update { it.copy(error = context.getString(R.string.adb_float_blocked)) }
            return
        }
        Notifier.showAdbSettingsBubble(context, context.getString(R.string.adb_title), expand = true)
        update { it.copy(status = context.getString(R.string.adb_float_started), error = "") }
    }

    SettingsSubScreen(title = stringResource(R.string.settings_adb_title), onBack = onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = uiState.adbScroll,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = if (wide) 30.dp else 16.dp,
                end = if (wide) 26.dp else 16.dp,
                top = 4.dp,
                bottom = 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                AdbCard(
                    title = stringResource(R.string.adb_mode_title),
                    body = stringResource(R.string.adb_mode_body),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ModeOption(
                            icon = TermFoldIcons.Globe,
                            title = stringResource(R.string.adb_mode_remote),
                            caption = stringResource(R.string.adb_mode_remote_caption),
                            selected = adb.mode == AdbMode.Remote,
                            modifier = Modifier.weight(1f),
                        ) {
                            if (adb.mode != AdbMode.Remote) {
                                AdbController.saveMode(context, AdbMode.Remote)
                                update { it.copy(mode = AdbMode.Remote, status = "", error = "") }
                            }
                        }
                        ModeOption(
                            icon = TermFoldIcons.DevicePhone,
                            title = stringResource(R.string.adb_mode_local),
                            caption = stringResource(R.string.adb_mode_local_caption),
                            selected = adb.mode == AdbMode.Localhost,
                            modifier = Modifier.weight(1f),
                        ) {
                            if (adb.mode != AdbMode.Localhost) {
                                AdbController.saveMode(context, AdbMode.Localhost)
                                update { it.copy(mode = AdbMode.Localhost, status = "", error = "") }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(
                            if (adb.mode == AdbMode.Localhost) R.string.adb_mode_local_help else R.string.adb_mode_remote_help,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                }
            }

            if (adb.busy || adb.status.isNotBlank() || adb.error.isNotBlank()) {
                item { AdbNotice(adb.busy, adb.status, adb.error) }
            }

            if (adb.installed == false && ready) {
                item {
                    AdbCard(
                        title = stringResource(R.string.adb_setup_title),
                        body = stringResource(R.string.adb_setup_body),
                    ) {
                        AdbButton(
                            label = stringResource(R.string.adb_setup_action),
                            enabled = !adb.busy,
                        ) {
                            run(context.getString(R.string.adb_setting_up)) { AdbController.ensure(context) }
                        }
                    }
                }
            }

            item {
                AdbCard(
                    title = stringResource(R.string.adb_nearby_title),
                    body = stringResource(R.string.adb_nearby_body),
                ) {
                    if (adb.scanning) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Palette.Accent,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.adb_scanning),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                            )
                        }
                    }
                    if (adb.discovered.isEmpty()) {
                        if (!adb.scanning) {
                            Text(
                                text = stringResource(R.string.adb_no_services),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextFaint,
                            )
                        }
                    } else {
                        Spacer(Modifier.height(8.dp))
                        adb.discovered.forEach { service ->
                            ServiceRow(service, adb.mode == AdbMode.Localhost) { useService(service) }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    AdbButton(
                        label = stringResource(R.string.adb_scan_again),
                        secondary = true,
                        enabled = !adb.busy,
                    ) {
                        discovery.stop()
                        discovery.start()
                    }
                }
            }

            if (adb.mode == AdbMode.Localhost) {
                item {
                    AdbCard(
                        title = stringResource(R.string.adb_local_helper_title),
                        body = stringResource(R.string.adb_local_helper_body),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AdbButton(
                                label = stringResource(R.string.adb_open_settings),
                                secondary = true,
                                modifier = Modifier.weight(1f),
                            ) { openDeveloperSettings() }
                            AdbButton(
                                label = stringResource(R.string.adb_float),
                                secondary = true,
                                modifier = Modifier.weight(1f),
                            ) { floatAsBubble() }
                        }
                    }
                }
            }

            item {
                AdbCard(
                    title = stringResource(R.string.adb_pair_title),
                    body = stringResource(
                        if (adb.mode == AdbMode.Localhost) R.string.adb_pair_body_local else R.string.adb_pair_body,
                    ),
                ) {
                    AdbField(
                        value = pairAddress,
                        onValueChange = { pairAddress = it },
                        label = stringResource(R.string.adb_pair_address),
                        placeholder = if (adb.mode == AdbMode.Localhost) {
                            stringResource(R.string.adb_pair_address_hint_local)
                        } else {
                            pairHost
                        },
                        keyboardType = if (adb.mode == AdbMode.Localhost) KeyboardType.Number else KeyboardType.Uri,
                    )
                    Spacer(Modifier.height(8.dp))
                    AdbField(
                        value = pairCode,
                        onValueChange = { value ->
                            if (value.length <= 6 && value.all(Char::isDigit)) pairCode = value
                        },
                        label = stringResource(R.string.adb_pair_code),
                        placeholder = stringResource(R.string.adb_pair_code_hint),
                        keyboardType = KeyboardType.Number,
                    )
                    Spacer(Modifier.height(10.dp))
                    AdbButton(
                        label = stringResource(R.string.adb_pair_action),
                        enabled = !adb.busy && pairCode.length == 6,
                    ) {
                        val address = addressFor(pairAddress)
                        when {
                            address == null -> update { it.copy(error = invalidAddress, status = "") }
                            !Regex("^\\d{6}$").matches(pairCode) -> update { it.copy(error = invalidCode, status = "") }
                            else -> run(context.getString(R.string.adb_pairing)) {
                                AdbController.pair(context, address, pairCode)
                            }
                        }
                    }
                }
            }

            item {
                AdbCard(
                    title = stringResource(R.string.adb_connect_title),
                    body = stringResource(R.string.adb_connect_body),
                ) {
                    AdbField(
                        value = connectAddress,
                        onValueChange = { connectAddress = it },
                        label = stringResource(R.string.adb_connect_address),
                        placeholder = if (adb.mode == AdbMode.Localhost) {
                            stringResource(R.string.adb_connect_address_hint_local)
                        } else {
                            connectHost
                        },
                        keyboardType = KeyboardType.Uri,
                    )
                    if (adb.lastAddress.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.adb_last_target, adb.lastAddress),
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AdbButton(
                            label = stringResource(R.string.adb_connect_action),
                            enabled = !adb.busy && adb.connected == null,
                            modifier = Modifier.weight(1f),
                        ) {
                            val address = addressFor(connectAddress)
                            if (address == null) {
                                update { it.copy(error = invalidAddress, status = "") }
                            } else {
                                run(context.getString(R.string.adb_connecting)) {
                                    val result = AdbController.connect(context, address)
                                    if (result.ok) {
                                        AdbController.saveAddress(context, address)
                                        connectAddress = address
                                        update { it.copy(lastAddress = address) }
                                    }
                                    result
                                }
                            }
                        }
                        if (adb.connected != null) {
                            AdbButton(
                                label = stringResource(R.string.adb_disconnect_action),
                                secondary = true,
                                modifier = Modifier.weight(1f),
                                enabled = !adb.busy,
                            ) {
                                run(context.getString(R.string.adb_disconnecting)) { AdbController.disconnect(context) }
                            }
                        }
                    }
                }
            }

            item {
                AdbCard(
                    title = stringResource(R.string.adb_status_title),
                    body = if (adb.installed == false) stringResource(R.string.adb_not_installed) else null,
                ) {
                    val connected = adb.connected
                    if (connected == null) {
                        Text(
                            text = stringResource(R.string.adb_status_none),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.TextDim,
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Palette.Green),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.adb_status_ready),
                                style = MaterialTheme.typography.bodyLarge,
                                color = Palette.Text,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = connected.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextDim,
                        )
                        Text(
                            text = connected.serial,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 12.sp),
                            color = Palette.TextFaint,
                        )
                    }
                    val others = adb.devices.filterNot { it.ready }
                    others.forEach { device ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "${device.serial} — ${device.state}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 12.sp),
                            color = Palette.Yellow,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    AdbButton(
                        label = stringResource(R.string.adb_refresh),
                        secondary = true,
                        enabled = !adb.busy,
                    ) {
                        update { it.copy(busy = true, status = context.getString(R.string.adb_refreshing), error = "") }
                        scope.launch {
                            val snapshot = AdbController.status(context)
                            update {
                                it.copy(
                                    busy = false,
                                    installed = snapshot.installed,
                                    devices = snapshot.devices,
                                    status = "",
                                    error = snapshot.error,
                                )
                            }
                        }
                    }
                }
            }

            if (adb.connected?.isLocal == true) {
                item {
                    AdbCard(
                        title = stringResource(R.string.adb_safety_title),
                        body = stringResource(R.string.adb_safety_body),
                    ) {
                        AdbButton(
                            label = stringResource(R.string.adb_turn_off_dev),
                            danger = true,
                            enabled = !adb.busy,
                        ) {
                            devOffSerial = adb.connected?.serial.orEmpty()
                            confirmDevOff = true
                        }
                    }
                }
            }

            item {
                AdbCard(
                    title = stringResource(R.string.adb_agents_title),
                    body = stringResource(R.string.adb_agents_body),
                ) {
                    Text(
                        text = "shellforge-adb status\n" +
                            "shellforge-adb install app-debug.apk\n" +
                            "shellforge-adb ui\n" +
                            "shellforge-adb screenshot",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = Mono,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                        ),
                        color = Palette.TextDim,
                    )
                }
            }
        }
    }

    if (confirmDevOff) {
        AlertDialog(
            onDismissRequest = { confirmDevOff = false },
            title = { Text(stringResource(R.string.adb_turn_off_confirm_title)) },
            text = { Text(stringResource(R.string.adb_turn_off_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDevOff = false
                        run(context.getString(R.string.adb_turning_off_dev)) {
                            AdbController.disableDeveloperOptions(context, devOffSerial)
                        }
                    },
                ) {
                    Text(stringResource(R.string.adb_turn_off_confirm), color = Palette.Pink)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDevOff = false }) {
                    Text(stringResource(R.string.action_cancel), color = Palette.TextDim)
                }
            },
            containerColor = Palette.Card,
            titleContentColor = Palette.Text,
            textContentColor = Palette.TextDim,
        )
    }
}

@Composable
private fun ModeOption(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    caption: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Field)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) Palette.Accent else Palette.BorderSoft,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
    ) {
        androidx.compose.material3.Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) Palette.Accent else Palette.TextDim,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.Text,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = caption,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) Palette.TextDim else Palette.TextFaint,
            maxLines = 2,
        )
    }
}

@Composable
private fun ServiceRow(service: AdbService, localhost: Boolean, onClick: () -> Unit) {
    val address = if (localhost) service.localAddress() else service.address
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.Field)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(
                    if (service.pairing) R.string.adb_pairing_service else R.string.adb_connect_service,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Text,
            )
            Text(
                text = address,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                color = Palette.TextDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(
                if (service.pairing) R.string.adb_use_for_pairing else R.string.adb_use_for_connecting,
            ),
            style = MaterialTheme.typography.labelSmall,
            color = Palette.Accent,
            maxLines = 1,
        )
    }
}

@Composable
private fun AdbNotice(busy: Boolean, status: String, error: String) {
    val isError = error.isNotBlank()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isError) Palette.Pink.copy(alpha = 0.12f) else Palette.AccentSoft)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp,
                color = Palette.Accent,
            )
            Spacer(Modifier.width(9.dp))
        }
        Text(
            text = if (isError) error else status,
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) Palette.Pink else Palette.Text,
        )
    }
}

@Composable
private fun AdbCard(
    title: String,
    body: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = Palette.Text,
        )
        if (!body.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextDim,
            )
        }
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun AdbField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    keyboardType: KeyboardType,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Palette.Text,
            unfocusedTextColor = Palette.Text,
            focusedContainerColor = Palette.Field,
            unfocusedContainerColor = Palette.Field,
            focusedBorderColor = Palette.Accent,
            unfocusedBorderColor = Palette.BorderSoft,
            focusedLabelColor = Palette.Accent,
            unfocusedLabelColor = Palette.TextDim,
            focusedPlaceholderColor = Palette.TextFaint,
            unfocusedPlaceholderColor = Palette.TextFaint,
            cursorColor = Palette.Accent,
        ),
    )
}

@Composable
private fun AdbButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    secondary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val background = when {
        !enabled -> Palette.Field
        danger -> Palette.Pink.copy(alpha = 0.16f)
        secondary -> Palette.Field
        else -> Palette.Accent
    }
    val foreground = when {
        !enabled -> Palette.TextFaint
        danger -> Palette.Pink
        secondary -> Palette.Text
        else -> Palette.OnAccent
    }
    Box(
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(background)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

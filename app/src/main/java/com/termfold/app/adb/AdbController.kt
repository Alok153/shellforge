package com.termfold.app.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.termfold.app.shell.GuestProcess
import com.termfold.app.shell.ShellPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque

/** Which adb this screen talks to. */
enum class AdbMode { Remote, Localhost }

/** One line of `adb devices -l`. */
data class AdbDevice(
    val serial: String,
    val state: String,
    val model: String = "",
    val android: String = "",
) {
    val ready: Boolean get() = state == "device"

    /** A connection through this phone's own loopback, rather than another device on the network. */
    val isLocal: Boolean get() =
        serial.startsWith("localhost:") || serial.startsWith("127.0.0.1:") || serial.startsWith("[::1]:")

    val label: String
        get() {
            val name = model.ifBlank { serial }
            return if (android.isBlank()) name else "$name · Android $android"
        }
}

/** An ADB service announced over mDNS by wireless debugging. */
data class AdbService(
    val name: String,
    val host: String,
    val port: Int,
    val pairing: Boolean,
) {
    val address: String
        get() = if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"

    /** A remote discovery also works through loopback when this phone is the target. */
    fun localAddress(): String = "localhost:$port"
}

/** Everything the ADB screen shows. Kept in [com.termfold.app.ui.screens.SettingsUiState]. */
data class AdbUiState(
    val mode: AdbMode = AdbMode.Remote,
    val installed: Boolean? = null,
    val busy: Boolean = false,
    val devices: List<AdbDevice> = emptyList(),
    val discovered: List<AdbService> = emptyList(),
    val scanning: Boolean = false,
    val lastAddress: String = "",
    val status: String = "",
    val error: String = "",
) {
    val connected: AdbDevice? get() = devices.firstOrNull { it.ready }
}

/** What a status refresh found. */
data class AdbSnapshot(
    val installed: Boolean,
    val devices: List<AdbDevice> = emptyList(),
    val error: String = "",
)

/** The result of a pair, connect, disconnect or maintenance action. */
data class AdbOutcome(
    val ok: Boolean,
    val message: String,
    val installed: Boolean = true,
    /** Null means "leave the device list as it is": a validation failure should not erase it. */
    val devices: List<AdbDevice>? = null,
)

/**
 * Talks to a test phone through Debian's `android-tools-adb` inside the bundled environment.
 *
 * The guest shares Android's network namespace, so `adb pair/connect` reaches the phone directly:
 * another phone over Wi-Fi or the hotspot, or this phone through `localhost`. The ADB key lives in
 * `~/.android` inside the persistent rootfs, so a pairing survives app restarts.
 *
 * The first action installs `android-tools-adb` (a small package, but apt has to update its lists
 * first). Until then the screen still works and says what it is waiting for.
 */
object AdbController {

    private const val TAG = "AdbController"
    private const val PREFS = "shellforge_adb"
    private const val KEY_MODE = "mode"
    private const val KEY_LAST = "last_address"

    private val installLock = Mutex()

    /** Settings and the last successful connection, restored when the screen opens again. */
    fun load(context: Context): AdbUiState {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val mode = if (prefs.getString(KEY_MODE, null) == "localhost") AdbMode.Localhost else AdbMode.Remote
        return AdbUiState(
            mode = mode,
            lastAddress = prefs.getString(KEY_LAST, "").orEmpty(),
            installed = isInstalled(context),
        )
    }

    fun saveMode(context: Context, mode: AdbMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, if (mode == AdbMode.Localhost) "localhost" else "remote")
            .apply()
    }

    fun saveAddress(context: Context, address: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST, address)
            .apply()
    }

    /** Cheap check for the UI; [status] asks the guest for the truth before using adb. */
    fun isInstalled(context: Context): Boolean {
        val rootfs = ShellPaths.rootfsDir(context)
        return File(rootfs, "usr/bin/adb").exists() ||
            File(rootfs, "usr/lib/android-sdk/platform-tools/adb").exists() ||
            File(rootfs, "usr/lib/android-sdk/adb").exists()
    }

    /**
     * Reads the current devices without installing anything. Safe to call when the Linux
     * environment is not ready yet: it returns [AdbSnapshot.installed] false instead of throwing.
     */
    suspend fun status(context: Context, details: Boolean = true): AdbSnapshot = withContext(Dispatchers.IO) {
        if (!ShellPaths.isReady(context)) {
            return@withContext AdbSnapshot(false, error = "The Linux environment is not ready yet.")
        }
        if (!isInstalled(context) && !commandExists(context, "adb")) {
            return@withContext AdbSnapshot(false)
        }
        val result = runCatching { GuestProcess.run(context, "adb devices -l", timeoutSeconds = 30) }
            .getOrElse { return@withContext AdbSnapshot(true, error = it.message ?: "Could not run adb.") }
        val (code, output) = result
        if (code != 0) {
            return@withContext AdbSnapshot(true, error = tidy(output))
        }
        val devices = parseDevices(output).map { device ->
            if (details && device.ready) device.copy(
                model = device.model.ifBlank { property(context, device.serial, "ro.product.model") },
                android = property(context, device.serial, "ro.build.version.release"),
            ) else device
        }
        AdbSnapshot(true, devices)
    }

    /** Installs the package if needed, without changing the connected devices. */
    suspend fun ensure(context: Context): AdbOutcome = withContext(Dispatchers.IO) {
        ensureAdb(context).fold(
            onSuccess = { version ->
                AdbOutcome(true, version, installed = true, devices = status(context).devices)
            },
            onFailure = { failure ->
                AdbOutcome(false, failure.message ?: "Could not set up ADB.", installed = isInstalled(context))
            },
        )
    }

    /**
     * `adb pair <ip:port> <code>`. Address validation happens before launching PRoot so a typo
     * gets a useful message instead of an adb usage dump.
     */
    suspend fun pair(context: Context, address: String, code: String): AdbOutcome = withContext(Dispatchers.IO) {
        val cleanAddress = normalizeAddress(address)
            ?: return@withContext AdbOutcome(false, "Enter an address like 192.168.1.50:37123.", installed = isInstalled(context))
        if (!Regex("^\\d{6}$").matches(code.trim())) {
            return@withContext AdbOutcome(false, "The pairing code is exactly six digits.", installed = isInstalled(context))
        }
        ensureAdb(context).onFailure {
            return@withContext AdbOutcome(false, it.message ?: "Could not install ADB.", installed = isInstalled(context))
        }
        val (exit, output) = GuestProcess.run(
            context,
            "adb pair ${quote(cleanAddress)} ${quote(code.trim())}",
            timeoutSeconds = 120,
        )
        val text = tidy(output)
        val success = output.contains("Successfully paired", ignoreCase = true) ||
            (exit == 0 && !output.contains("failed", ignoreCase = true) && !output.contains("error", ignoreCase = true))
        if (!success) {
            AdbOutcome(false, text.ifBlank { "Pairing failed (adb exited with $exit)." }, installed = true)
        } else {
            val devices = status(context).devices
            AdbOutcome(
                true,
                "Paired. Now connect using the connection port shown under Wireless debugging.",
                installed = true,
                devices = devices,
            )
        }
    }

    /** `adb connect <ip:port>`, then waits briefly for the device to become usable. */
    suspend fun connect(context: Context, address: String): AdbOutcome = withContext(Dispatchers.IO) {
        val cleanAddress = normalizeAddress(address)
            ?: return@withContext AdbOutcome(false, "Enter an address like 192.168.1.50:37123.", installed = isInstalled(context))
        ensureAdb(context).onFailure {
            return@withContext AdbOutcome(false, it.message ?: "Could not install ADB.", installed = isInstalled(context))
        }
        val (exit, output) = GuestProcess.run(
            context,
            "adb connect ${quote(cleanAddress)}",
            timeoutSeconds = 60,
        )
        val text = tidy(output)
        val success = output.contains("connected to", ignoreCase = true) ||
            output.contains("already connected", ignoreCase = true)
        if (!success && exit != 0) {
            return@withContext AdbOutcome(false, text.ifBlank { "Connecting failed (adb exited with $exit)." }, installed = true)
        }
        // adb prints the address it actually used; a hostname may be resolved to an IP and the
        // device list shows that form, not what the user typed.
        val target = Regex("connected to\\s+(\\S+)", RegexOption.IGNORE_CASE)
            .find(output)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: cleanAddress
        // Wireless debugging accepts the TCP connection before the device finishes authorising
        // and enumerating itself; a short poll avoids showing "offline" for a second. The poll
        // skips model/version lookups: each one is a separate guest process, and they are only
        // needed for the final display.
        var devices = emptyList<AdbDevice>()
        for (attempt in 0 until 10) {
            devices = status(context, details = false).devices
            if (devices.any { it.ready && (it.serial == target || it.serial == cleanAddress) }) break
            delay(400)
        }
        if (devices.any { it.ready && (it.serial == target || it.serial == cleanAddress) }) {
            saveAddress(context, target)
            val detailed = status(context).devices
            AdbOutcome(true, "Connected to $target.", installed = true, devices = detailed)
        } else {
            val state = devices.firstOrNull { it.serial == target || it.serial == cleanAddress }?.state
            val message = when (state) {
                "unauthorized" -> "Connected, but the phone has not authorised this computer yet. Accept the prompt on the phone."
                null -> text.ifBlank { "adb reported success, but the device did not appear in `adb devices`." }
                else -> "Connected, but the device is $state."
            }
            AdbOutcome(false, message, installed = true, devices = devices)
        }
    }

    /** Drops the selected device (or every device when no serial is given). */
    suspend fun disconnect(context: Context): AdbOutcome = withContext(Dispatchers.IO) {
        if (!ShellPaths.isReady(context) || !isInstalled(context)) {
            return@withContext AdbOutcome(false, "ADB is not set up yet.", installed = false)
        }
        val (_, before) = GuestProcess.run(context, "adb devices -l", timeoutSeconds = 30)
        val target = parseDevices(before).firstOrNull { it.ready }?.serial
        val command = if (target == null) "adb disconnect" else "adb disconnect ${quote(target)}"
        val (exit, output) = GuestProcess.run(context, command, timeoutSeconds = 30)
        val devices = status(context).devices
        AdbOutcome(
            exit == 0 || output.contains("disconnected", ignoreCase = true),
            tidy(output).ifBlank { "Disconnected." },
            installed = true,
            devices = devices,
        )
    }

    /**
     * The localhost-only safety switch: turning wireless debugging off again when the user is
     * done testing this device. It is deliberately explicit; there is no silent version.
     */
    suspend fun disableDeveloperOptions(context: Context, serial: String): AdbOutcome = withContext(Dispatchers.IO) {
        if (serial.isBlank()) return@withContext AdbOutcome(false, "No local device is connected.")
        val (exit, output) = GuestProcess.run(
            context,
            "adb -s ${quote(serial)} shell settings put global development_settings_enabled 0",
            timeoutSeconds = 30,
        )
        val settings = GuestProcess.run(
            context,
            "adb -s ${quote(serial)} shell settings get global development_settings_enabled",
            timeoutSeconds = 30,
        ).second.trim()
        val turnedOff = settings == "0"
        // Turning the developer switch off usually kills wireless debugging, so drop the now-dead
        // adb connection too instead of leaving a stale "device" entry behind.
        runCatching { GuestProcess.run(context, "adb disconnect ${quote(serial)}", timeoutSeconds = 20) }
        val devices = status(context).devices
        AdbOutcome(
            ok = exit == 0 && turnedOff,
            message = when {
                turnedOff -> "Developer options were turned off. The ADB connection was closed."
                exit != 0 -> tidy(output).ifBlank { "The phone refused the settings change." }
                else -> "The setting did not change (it still reads $settings)."
            },
            installed = true,
            devices = devices,
        )
    }

    /**
     * Installs `android-tools-adb` on first use (Debian 13 names the package `adb`). The lock
     * means two taps cannot start two apt runs; after the first completes the cheap file check
     * skips the work entirely.
     */
    private suspend fun ensureAdb(context: Context): Result<String> {
        if (!ShellPaths.isReady(context)) {
            return Result.failure(IllegalStateException("The Linux environment is not ready yet. Open a Shell once to finish setup."))
        }
        return installLock.withLock {
            if (isInstalled(context) || commandExists(context, "adb")) {
                return@withLock Result.success("ADB is already installed.")
            }
            val install = runCatching {
                GuestProcess.run(
                    context,
                    """
                    set -e
                    export DEBIAN_FRONTEND=noninteractive
                    mkdir -p /root/.android
                    chmod 700 /root/.android
                    if ! command -v adb >/dev/null 2>&1; then
                      apt-get update -qq
                      # Debian 13 calls the package adb; android-tools-adb is the older name.
                      apt-get install -y --no-install-recommends android-tools-adb ||
                        apt-get install -y --no-install-recommends adb
                    fi
                    adb start-server >/dev/null 2>&1 || true
                    command -v adb
                    adb version | head -n 1
                    """.trimIndent(),
                    timeoutSeconds = 900,
                )
            }.getOrElse {
                return@withLock Result.failure(
                    IllegalStateException(it.message ?: "Could not start the Linux environment."),
                )
            }
            val (code, output) = install
            if (code != 0) {
                val detail = tidy(output).lines().filter { it.isNotBlank() }.takeLast(6).joinToString("\n")
                Log.w(TAG, "ADB install failed: $detail")
                return@withLock Result.failure(
                    IllegalStateException(detail.ifBlank { "Installing android-tools-adb failed (exit $code)." }),
                )
            }
            val version = output.lineSequence().firstOrNull { it.contains("Android Debug Bridge", ignoreCase = true) }
                ?: "ADB is ready."
            Result.success(version.trim())
        }
    }

    private fun commandExists(context: Context, command: String): Boolean = runCatching {
        val (code, output) = GuestProcess.run(context, "command -v ${quote(command)}", timeoutSeconds = 20)
        code == 0 && output.trim().isNotBlank()
    }.getOrDefault(false)

    private fun property(context: Context, serial: String, name: String): String = runCatching {
        val (_, output) = GuestProcess.run(
            context,
            "adb -s ${quote(serial)} shell getprop ${quote(name)}",
            timeoutSeconds = 30,
        )
        output.trim().replace("\r", "")
    }.getOrDefault("")

    /** Accepts `host:port`, a bare pairing port in localhost mode, or an IPv6 bracket form. */
    internal fun normalizeAddress(input: String): String? {
        val value = input.trim()
        if (value.matches(Regex("^\\d{1,5}$"))) {
            val port = value.toIntOrNull() ?: return null
            return if (port in 1..65535) "localhost:$port" else null
        }
        if (!Regex("^[A-Za-z0-9._:\\-\\[\\]]+$").matches(value)) return null
        val colon = value.lastIndexOf(':')
        if (colon <= 0 || colon == value.lastIndex) return null
        val port = value.substring(colon + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return value
    }

    /** Quotes one argument for the guest shell. */
    internal fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    internal fun tidy(output: String): String = output
        .replace("\r\n", "\n")
        .lineSequence()
        .map { it.trimEnd() }
        .filterNot { it.startsWith("* daemon ") || it.startsWith("adb server version") }
        .joinToString("\n")
        .trim()

    /**
     * Parses `adb devices -l` without trusting its heading or daemon chatter. The state is the
     * second token; `model:` and `transport_id:` only appear on the long form.
     */
    internal fun parseDevices(output: String): List<AdbDevice> {
        val devices = linkedMapOf<String, AdbDevice>()
        output.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isBlank() || line.startsWith("List of devices") || line.startsWith("*")) return@forEach
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 2) return@forEach
            val serial = parts[0]
            val state = parts[1]
            if (state !in setOf("device", "offline", "unauthorized", "connecting", "recovery", "sideload", "bootloader")) {
                return@forEach
            }
            val model = parts.drop(2)
                .firstOrNull { it.startsWith("model:") }
                ?.removePrefix("model:")
                ?.replace('_', ' ')
                .orEmpty()
            devices[serial] = AdbDevice(serial, state, model)
        }
        return devices.values.toList()
    }
}

/**
 * Finds wireless-debugging services with Android's own NsdManager.
 *
 * mDNS is a multicast protocol; on Wi-Fi Android only delivers it to an app that holds a
 * multicast lock, so the lock lives exactly as long as the screen is open. Results are resolved
 * one at a time because several devices' `NsdManager` implementations reject parallel resolves.
 */
class AdbDiscovery(
    context: Context,
    private val onUpdate: (services: List<AdbService>, scanning: Boolean) -> Unit,
) {
    companion object {
        const val PAIRING = "_adb-tls-pairing._tcp."
        const val CONNECT = "_adb-tls-connect._tcp."
    }

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val found = linkedMapOf<String, AdbService>()
    private val pending = ArrayDeque<Pair<NsdServiceInfo, Boolean>>()
    private val lock = Any()
    private var resolving = false
    private var running = false
    private var multicast: WifiManager.MulticastLock? = null

    fun start() {
        if (running) return
        running = true
        found.clear()
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicast = runCatching {
            wifi?.createMulticastLock("shellforge-adb-nsd")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        discover(PAIRING, pairing = true)
        discover(CONNECT, pairing = false)
        publish()
    }

    fun stop() {
        if (!running) return
        running = false
        listeners.toList().forEach { listener ->
            runCatching { nsd?.stopServiceDiscovery(listener) }
        }
        listeners.clear()
        runCatching { multicast?.release() }
        multicast = null
        publish()
    }

    private fun discover(type: String, pairing: Boolean) {
        val manager = nsd
        if (manager == null) {
            publish()
            return
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = publish()

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.startsWith(type)) enqueue(serviceInfo, pairing)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    found.entries.removeAll { (_, service) ->
                        service.pairing == pairing && service.name == serviceInfo.serviceName
                    }
                }
                publish()
            }

            override fun onDiscoveryStopped(serviceType: String) = publish()

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w("AdbDiscovery", "Could not discover $serviceType (error $errorCode)")
                publish()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        listeners += listener
        runCatching { manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure {
                Log.w("AdbDiscovery", "Could not start discovery for $type", it)
                listeners.remove(listener)
            }
    }

    private fun enqueue(serviceInfo: NsdServiceInfo, pairing: Boolean) {
        synchronized(lock) {
            pending.addLast(serviceInfo to pairing)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    private fun resolveNext() {
        val next = synchronized(lock) {
            if (pending.isEmpty()) {
                resolving = false
                return
            }
            pending.removeFirst()
        }
        val manager = nsd
        if (manager == null) {
            resolveNext()
            return
        }
        runCatching {
            manager.resolveService(next.first, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    resolveNext()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host?.hostAddress?.substringBefore('%').orEmpty()
                    if (host.isNotBlank() && serviceInfo.port in 1..65535) {
                        val key = "${next.second}|$host|${serviceInfo.port}"
                        synchronized(lock) {
                            found[key] = AdbService(
                                name = serviceInfo.serviceName.orEmpty(),
                                host = host,
                                port = serviceInfo.port,
                                pairing = next.second,
                            )
                        }
                        publish()
                    }
                    resolveNext()
                }
            })
        }.onFailure {
            Log.w("AdbDiscovery", "Could not resolve ${next.first.serviceName}", it)
            resolveNext()
        }
    }

    private fun publish() {
        val services = synchronized(lock) {
            found.values.sortedWith(compareBy({ !it.pairing }, { it.port }, { it.name }))
        }
        val scanning = running
        main.post { onUpdate(services, scanning) }
    }
}

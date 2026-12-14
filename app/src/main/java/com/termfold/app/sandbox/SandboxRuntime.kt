package com.termfold.app.sandbox

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import com.termfold.app.shell.ShellPaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Main-process owner of the two sandbox slots.
 *
 * The Settings screen, the Files & Sessions preview panel and the `shellforge-sandbox` bridge all
 * go through this object, so there is one list of what is running and one selected APK. Starts and
 * stops still happen in [SandboxController]; the extra work here is bookkeeping, persistence for
 * the CLI, and a binder to the slot process for frames and input.
 */
object SandboxRuntime {

    data class SlotState(
        val slot: String,
        val packageName: String,
        val hooks: String,
        val startedAt: Long,
        val windowAttached: Boolean = false,
        val lastEvent: String = "",
    )

    data class State(
        val apk: SandboxApk? = null,
        val slots: Map<String, SlotState> = emptyMap(),
        val totalRamBytes: Long = 0L,
        val lowRam: Boolean = false,
        val revision: Long = 0L,
    ) {
        fun slotFor(packageName: String): SlotState? =
            slots.values.firstOrNull { it.packageName == packageName }
    }

    private const val STATE_FILE = "root/.shellforge/sandbox/selected.json"

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var initialized = false

    private val connections = java.util.concurrent.ConcurrentHashMap<String, Connection>()

    // Replies from the slot process are delivered here, never on the UI thread: screenshot() and
    // input() block while they wait, and posting the reply to the main looper would deadlock them.
    private val replyThread: HandlerThread by lazy {
        HandlerThread("sandbox-reply").apply { start() }
    }
    private val replyHandler: Handler by lazy { Handler(replyThread.looper) }

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        val total = SandboxController.totalRamBytes(context)
        val selected = readSelection(context)
        _state.value = State(
            apk = selected,
            totalRamBytes = total,
            lowRam = SandboxController.isLowRam(context),
        )
    }

    /** Replaces the selected APK. Slots must be stopped, or the file could change under one. */
    @Synchronized
    fun install(context: Context, source: File): Result<SandboxApk> {
        initialize(context)
        if (_state.value.slots.isNotEmpty()) {
            return Result.failure(IllegalStateException("Stop both slots before installing another APK"))
        }
        return SandboxApkReader.read(context, source).onSuccess { apk ->
            _state.update { it.copy(apk = apk, revision = it.revision + 1) }
            runCatching { writeSelection(context, apk) }
        }
    }

    @Synchronized
    fun install(context: Context, uri: android.net.Uri): Result<SandboxApk> {
        initialize(context)
        if (_state.value.slots.isNotEmpty()) {
            return Result.failure(IllegalStateException("Stop both slots before installing another APK"))
        }
        return SandboxApkReader.read(context, uri).onSuccess { apk ->
            _state.update { it.copy(apk = apk, revision = it.revision + 1) }
            runCatching { writeSelection(context, apk) }
        }
    }

    /**
     * Starts one slot. [force] is the low-RAM confirmation the Settings screen asks for; the CLI
     * passes it explicitly instead of silently allocating two processes on a small phone.
     */
    @Synchronized
    fun run(
        context: Context,
        packageName: String,
        slot: String? = null,
        force: Boolean = false,
    ): Result<SlotState> {
        initialize(context)
        val current = _state.value
        val apk = current.apk
            ?: return Result.failure(IllegalStateException("No APK installed; run sandbox_install first"))
        if (apk.packageName != packageName) {
            return Result.failure(
                IllegalArgumentException(
                    "Installed APK is ${apk.packageName}, not $packageName; install it first",
                ),
            )
        }
        current.slotFor(packageName)?.let { return Result.success(it) }
        if (current.lowRam && !force) {
            return Result.failure(
                IllegalStateException(
                    "This device reports less than 8 GB of RAM; pass force=true to launch anyway",
                ),
            )
        }
        val chosen = if (slot != null) {
            runCatching { normalizeSlot(slot) }.getOrElse { return Result.failure(it) }
        } else {
            SandboxController.slots.firstOrNull { it !in current.slots }
                ?: return Result.failure(
                    IllegalStateException("Both sandbox slots are already running"),
                )
        }
        if (chosen in current.slots) {
            return Result.failure(IllegalStateException("Slot ${SandboxController.slotLabel(chosen)} is already running"))
        }
        return SandboxController.start(context, chosen, apk.path, apk.packageName).map {
            val running = SlotState(
                slot = chosen,
                packageName = apk.packageName,
                hooks = "connecting",
                startedAt = System.currentTimeMillis(),
            )
            _state.update {
                it.copy(slots = it.slots + (chosen to running), revision = it.revision + 1)
            }
            bind(context, chosen)
            running
        }
    }

    /** Stops by package name, or by slot (`P0`, `p1`, `:sandbox_p0`). Returns what was stopped. */
    @Synchronized
    fun stop(context: Context, target: String): List<String> {
        initialize(context)
        val wanted = target.trim()
        val matched = _state.value.slots.values.filter { slot ->
            slot.packageName == wanted ||
                slot.slot == wanted ||
                SandboxController.slotLabel(slot.slot).equals(wanted, ignoreCase = true)
        }
        matched.forEach { stopSlot(context, it.slot) }
        return matched.map { SandboxController.slotLabel(it.slot) }
    }

    @Synchronized
    fun stopAll(context: Context) {
        _state.value.slots.keys.toList().forEach { stopSlot(context, it) }
    }

    @Synchronized
    fun logs(context: Context, packageName: String, lines: Int = 40): List<String> =
        SandboxLogStore.tailForPackage(context, packageName, lines)

    /** The most recently started slot; what `screenshot` with no package targets. */
    fun activeSlot(): SlotState? = _state.value.slots.values.maxByOrNull { it.startedAt }

    /**
     * The raw frame from the hosted guest window. [packageName] may be blank to use the active
     * slot, which is what `shellforge-sandbox screenshot` does.
     */
    fun screenshot(context: Context, packageName: String = ""): Result<ByteArray> {
        initialize(context)
        val slot = if (packageName.isBlank()) {
            activeSlot()
        } else {
            _state.value.slotFor(packageName)
        } ?: return Result.failure(
            IllegalStateException(
                if (packageName.isBlank()) "No sandbox slot is running"
                else "$packageName is not running in a sandbox slot",
            ),
        )
        if (connections[slot.slot]?.messenger == null) {
            return Result.failure(
                IllegalStateException("Slot ${SandboxController.slotLabel(slot.slot)} is not connected yet"),
            )
        }
        val reply = request(
            slot.slot,
            SandboxSlotService.MSG_SCREENSHOT,
            timeoutMs = 15_000,
        ) ?: return Result.failure(IllegalStateException("The sandbox slot did not answer"))
        reply.getString(SandboxSlotService.KEY_ERROR)?.let {
            return Result.failure(IllegalStateException(it))
        }
        val frame = reply.getByteArray(SandboxSlotService.KEY_PNG)
            ?: return Result.failure(IllegalStateException("The sandbox returned no frame"))
        if (frame.isEmpty()) {
            return Result.failure(IllegalStateException("The sandbox returned an empty frame"))
        }
        return Result.success(frame)
    }

    /** Forwards one UI action to the guest display. */
    fun input(
        context: Context,
        packageName: String,
        action: String,
        argsJson: String = "{}",
    ): Result<String> {
        initialize(context)
        val slot = if (packageName.isBlank()) {
            activeSlot()
        } else {
            _state.value.slotFor(packageName)
        } ?: return Result.failure(
            IllegalStateException(
                if (packageName.isBlank()) "No sandbox slot is running"
                else "$packageName is not running in a sandbox slot",
            ),
        )
        if (connections[slot.slot]?.messenger == null) {
            return Result.failure(
                IllegalStateException("Slot ${SandboxController.slotLabel(slot.slot)} is not connected yet"),
            )
        }
        val data = Bundle().apply {
            putString(SandboxSlotService.KEY_ACTION, action)
            putString(SandboxSlotService.KEY_ARGS, argsJson)
        }
        val reply = request(
            slot.slot,
            SandboxSlotService.MSG_INPUT,
            data,
            timeoutMs = 10_000,
        ) ?: return Result.failure(IllegalStateException("The sandbox slot did not answer"))
        reply.getString(SandboxSlotService.KEY_ERROR)?.let {
            return Result.failure(IllegalStateException(it))
        }
        return Result.success(reply.getString(SandboxSlotService.KEY_RESULT) ?: "{}")
    }

    fun statusJson(context: Context): JSONObject {
        initialize(context)
        val current = _state.value
        val slots = org.json.JSONArray()
        var active: SlotState? = null
        current.slots.values.sortedBy { it.startedAt }.forEach { slot ->
            // Ask the slot process for the live window state; the cached value is only the last
            // observed one and may predate the first resume.
            val reply = if (connections[slot.slot]?.messenger != null) {
                request(slot.slot, SandboxSlotService.MSG_STATUS, timeoutMs = 1_200)
            } else {
                null
            }
            val hooks = reply?.getString(SandboxSlotService.KEY_HOOKS) ?: slot.hooks
            val window = reply?.getBoolean(SandboxSlotService.KEY_WINDOW, false)
                ?: slot.windowAttached
            val lastEvent = lastEvent(context, slot.packageName)
            val running = slot.copy(
                hooks = hooks,
                windowAttached = window,
                lastEvent = lastEvent,
            )
            active = running
            slots.put(
                JSONObject()
                    .put("slot", running.slot)
                    .put("label", SandboxController.slotLabel(running.slot))
                    .put("package", running.packageName)
                    .put("hooks", running.hooks)
                    .put("window_attached", running.windowAttached)
                    .put("last_event", running.lastEvent)
                    .put("started_at", running.startedAt),
            )
        }
        val apk = current.apk?.let {
            JSONObject()
                .put("package", it.packageName)
                .put("label", it.label)
                .put("version", it.versionName)
                .put("min_sdk", it.minSdk)
                .put("size", it.sizeBytes)
                .put("path", it.path)
        } ?: JSONObject.NULL
        return JSONObject()
            .put("apk", apk)
            .put("slots", slots)
            .put("active_slot", active?.let { SandboxController.slotLabel(it.slot) } ?: JSONObject.NULL)
            .put("active_package", active?.packageName ?: JSONObject.NULL)
            .put("window_attached", active?.windowAttached ?: false)
            .put("last_event", active?.lastEvent ?: JSONObject.NULL)
            .put("total_ram", current.totalRamBytes)
            .put("low_ram", current.lowRam)
    }

    /** Last event line for a package, flattened to `stage: message` for `status` output. */
    private fun lastEvent(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        val raw = SandboxLogStore.rawTail(context, 200).lastOrNull { line ->
            val json = runCatching { JSONObject(line) }.getOrNull()
            json != null && (
                json.optString("package") == packageName ||
                    json.optString("package") == "unknown"
                )
        } ?: return ""
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return raw.take(400)
        val stage = json.optString("stage")
        val message = json.optString("message").replace('\n', ' ').take(240)
        val time = json.optString("time")
        return listOf(time, stage, message).filter { it.isNotBlank() }.joinToString(" · ")
    }

    private fun normalizeSlot(raw: String): String {
        val value = raw.trim().lowercase()
        return when (value) {
            "p0", "0", "sandbox_p0", ":sandbox_p0" -> SandboxController.SLOT_P0
            "p1", "1", "sandbox_p1", ":sandbox_p1" -> SandboxController.SLOT_P1
            else -> throw IllegalArgumentException("Unknown sandbox slot $raw (use p0 or p1)")
        }
    }

    private fun bind(context: Context, slot: String) {
        if (connections.containsKey(slot)) return
        val connection = Connection(slot)
        val intent = android.content.Intent(context, serviceClass(slot))
        val bound = runCatching {
            context.applicationContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (bound) {
            connections[slot] = connection
        } else {
            updateHooks(slot, "control channel unavailable")
        }
    }

    /**
     * Sends one message to a slot and waits for its reply. Callers run off the UI thread (the
     * bridge loop, the preview's IO coroutine); the reply is posted to [replyHandler] so this can
     * never deadlock against the main looper.
     */
    private fun request(
        slot: String,
        what: Int,
        data: Bundle? = null,
        timeoutMs: Long = 3_000,
    ): Bundle? {
        val messenger = connections[slot]?.messenger ?: return null
        val latch = CountDownLatch(1)
        var result: Bundle? = null
        val responseHandler = Handler(replyThread.looper) { reply ->
            result = reply.data
            latch.countDown()
            true
        }
        val message = Message.obtain(null, what).apply {
            replyTo = Messenger(responseHandler)
            this.data = data
        }
        if (!runCatching { messenger.send(message) }.isSuccess) return null
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result
    }

    private fun stopSlot(context: Context, slot: String) {
        SandboxController.stop(context, slot)
        connections.remove(slot)?.let { connection ->
            runCatching { context.applicationContext.unbindService(connection) }
        }
        _state.update {
            it.copy(slots = it.slots - slot, revision = it.revision + 1)
        }
    }

    private fun updateHooks(slot: String, hooks: String) {
        _state.update { state ->
            val running = state.slots[slot] ?: return@update state
            state.copy(
                slots = state.slots + (slot to running.copy(hooks = hooks)),
                revision = state.revision + 1,
            )
        }
    }

    private fun updateStatus(slot: String, hooks: String, window: Boolean) {
        _state.update { state ->
            val running = state.slots[slot] ?: return@update state
            state.copy(
                slots = state.slots + (
                    slot to running.copy(hooks = hooks, windowAttached = window)
                    ),
                revision = state.revision + 1,
            )
        }
    }

    private fun serviceClass(slot: String): Class<*> = when (slot) {
        SandboxController.SLOT_P0 -> SandboxSlotP0Service::class.java
        else -> SandboxSlotP1Service::class.java
    }

    private class Connection(private val slot: String) : ServiceConnection {
        @Volatile
        var messenger: Messenger? = null

        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val channel = service?.let(::Messenger)
            messenger = channel
            if (channel == null) {
                updateHooks(slot, "slot returned no control channel")
                return
            }
            // Ask for the hook summary without blocking the main thread: the reply arrives on the
            // same helper thread used by screenshot/input.
            val handler = Handler(replyThread.looper) { reply ->
                updateStatus(
                    slot = slot,
                    hooks = reply.data?.getString(SandboxSlotService.KEY_HOOKS) ?: "connected",
                    window = reply.data?.getBoolean(SandboxSlotService.KEY_WINDOW, false) ?: false,
                )
                true
            }
            runCatching {
                channel.send(
                    Message.obtain(null, SandboxSlotService.MSG_STATUS).apply {
                        replyTo = Messenger(handler)
                    },
                )
            }.onFailure { updateHooks(slot, "control channel connected") }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            messenger = null
            // The notification Stop action and a process death both arrive here. Remove the
            // slot from the main-process list so the UI/CLI do not claim a dead guest is running.
            connections.remove(slot)
            _state.update { state ->
                state.copy(slots = state.slots - slot, revision = state.revision + 1)
            }
        }
    }

    private fun stateFile(context: Context): File =
        File(ShellPaths.rootfsDir(context), STATE_FILE)

    private fun writeSelection(context: Context, apk: SandboxApk) {
        val file = stateFile(context)
        file.parentFile?.mkdirs()
        file.writeText(
            JSONObject()
                .put("path", apk.path)
                .put("package", apk.packageName)
                .put("label", apk.label)
                .put("version", apk.versionName)
                .put("size", apk.sizeBytes)
                .put("min_sdk", apk.minSdk)
                .toString(),
        )
    }

    private fun readSelection(context: Context): SandboxApk? = runCatching {
        val file = stateFile(context)
        if (!file.isFile) return@runCatching null
        val json = JSONObject(file.readText())
        val path = json.optString("path")
        if (path.isBlank() || !File(path).isFile) return@runCatching null
        SandboxApk(
            path = path,
            packageName = json.optString("package"),
            label = json.optString("label").ifBlank { json.optString("package") },
            versionName = json.optString("version"),
            sizeBytes = json.optLong("size"),
            minSdk = json.optInt("min_sdk"),
        )
    }.getOrNull()
}

package com.termfold.app.sandbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.termfold.app.MainActivity
import com.termfold.app.R
import com.termfold.app.notify.Notifier

/**
 * The service that owns a slot process. It does not render UI: starting it creates the isolated
 * `:sandbox_pN` process, asks the bundled native runtime to start the guest APK, and writes the
 * outcome to the durable sandbox log. Stopping it destroys the process, which is the only reliable
 * way to release every resource a virtualized app might have claimed.
 *
 * The service exposes a small [Messenger] control channel (status, screenshot, input). It has to be
 * a Messenger rather than a local Binder because `:sandbox_p0` and `:sandbox_p1` are separate
 * processes; a direct Binder cast would silently fail there. All hook work stays in the slot and
 * a missing or incompatible library (notably on new Android releases such as Android 17) is caught
 * here, never in the main app.
 */
abstract class SandboxSlotService : Service() {

    abstract val slot: String

    @Volatile
    private var packageName: String = "unknown"

    @Volatile
    private var apkPath: String = ""

    @Volatile
    private var hookSummary: String = "not loaded"

    @Volatile
    private var crashLoggerInstalled = false

    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        active = this
        ensureChannel()
        thread = HandlerThread("sandbox-control").apply { start() }
        messenger = Messenger(Handler(thread.looper) { message ->
            handle(message)
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SandboxLogStore.record(this, slot, packageName, "stop", "stop action from notification")
            stopSelf()
            // A bound main-process client would normally keep the service alive, but the
            // notification's Stop must be immediate and unconditional. Give stopSelf a moment
            // to run onDestroy when there is no binding, then kill the isolated process.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                { android.os.Process.killProcess(android.os.Process.myPid()) },
                300,
            )
            return START_NOT_STICKY
        }
        packageName = intent?.getStringExtra(EXTRA_PACKAGE)
            ?.takeIf { it.isNotBlank() }
            ?: "unknown"
        apkPath = intent?.getStringExtra(EXTRA_APK).orEmpty()
        startSlotForeground()

        SandboxLogStore.record(
            this,
            slot,
            packageName,
            "start",
            "pid=${android.os.Process.myPid()} sdk=${android.os.Build.VERSION.SDK_INT} " +
                "apk=${apkPath.ifBlank { "none" }}",
        )
        // Native guest output, breadcrumbs and uncaught exceptions come back through this sink.
        SandboxHooks.installLogger { stage, message ->
            SandboxLogStore.record(this, slot, packageName, stage, message)
        }
        installUncaughtExceptionLogger()
        when (val hooks = SandboxHooks.open(apkPath, packageName)) {
            is HookStatus.Ready -> {
                hookSummary = "ready ${hooks.version} started=${hooks.started}"
                SandboxLogStore.record(
                    this,
                    slot,
                    packageName,
                    if (hooks.started) "hooks" else "fallback",
                    if (hooks.started) "ready ${hooks.version}; ${hooks.detail}" else hooks.detail,
                )
            }
            is HookStatus.Fallback -> {
                hookSummary = hooks.message
                SandboxLogStore.record(this, slot, packageName, "fallback", hooks.message)
            }
        }

        if (apkPath.isNotBlank()) {
            // The Java/Kotlin half is deliberately separate from the native start: a reflection
            // change on a future Android release falls back per stage and must never turn a
            // working slot into a failed one. Hosting is attempted even when the native hook
            // runtime reports a fallback, because the guest window and its Kotlin/Java UI may
            // still be usable; the display event records exactly what happened.
            val virtualization = runCatching {
                SandboxVirtualization.install(this, slot, apkPath, packageName)
            }.getOrElse { error ->
                SandboxLogStore.record(
                    this,
                    slot,
                    packageName,
                    "launch",
                    "fallback: virtualization threw ${error.javaClass.simpleName}" +
                        (error.message?.takeIf { it.isNotBlank() }
                            ?.let { ": ${it.take(240)}" }.orEmpty()),
                )
                null
            }
            if (virtualization != null) {
                hookSummary = "$hookSummary; ${virtualization.summary}"
                launchStub(virtualization.guest)
            }
        } else {
            SandboxLogStore.record(
                this,
                slot,
                packageName,
                "launch",
                "fallback: no APK path was supplied to the slot service",
            )
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (active === this) active = null
        SandboxLogStore.record(this, slot, packageName, "stop", "service destroyed")
        runCatching { thread.quitSafely() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
        // The slot process exists only for this service. Killing it guarantees that no JNI hook,
        // thread or cached APK handle survives a Stop Sandbox action.
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /**
     * A slot is intentionally independent of the main task. Removing ShellForge from Recents
     * must not kill a guest that the user is driving from the CLI or MCP; only the notification
     * Stop action, the UI, or `shellforge-sandbox stop` may do that.
     */
    override fun onTaskRemoved(rootIntent: Intent?) = Unit

    private fun startSlotForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, notificationId(), notification(), type)
        }.onFailure {
            SandboxLogStore.record(
                this,
                slot,
                packageName,
                "fallback",
                "foreground notification failed: ${it.javaClass.simpleName}: ${it.message}",
            )
        }
    }

    private fun notification(): Notification {
        val stub = if (slot == SandboxController.SLOT_P0) {
            SandboxStubActivityP0::class.java
        } else {
            SandboxStubActivityP1::class.java
        }
        val open = PendingIntent.getActivity(
            this,
            notificationId(),
            Intent(this, stub).apply {
                // Reuse the slot's dedicated task affinity. MULTIPLE_TASK used to create a second
                // MainActivity task on every tap; SINGLE_TOP + REORDER_TO_FRONT resumes the live
                // guest window instead.
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                )
                putExtra(EXTRA_PACKAGE, packageName)
                putExtra(EXTRA_APK, apkPath)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            notificationId() + 1,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_SANDBOX)
            .setSmallIcon(R.drawable.ic_stat_termfold)
            .setContentTitle(getString(R.string.sandbox_notification_title, packageName, slotLabel))
            .setContentText(getString(R.string.sandbox_notification_body))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.sandbox_notification_stop), stop)
            .build()
    }

    /**
     * Replaces the ongoing "running" notification before the slot process dies. The replacement
     * opens ShellForge's APK Sandbox screen, not the manifest stub, so tapping it can never
     * resurrect a dead "Guest Activity is not prepared yet" window. STOP_FOREGROUND_DETACH keeps
     * the updated notification posted after the service/process goes away.
     */
    private fun postCrashNotification() {
        runCatching {
            val open = PendingIntent.getActivity(
                this,
                notificationId() + 2,
                Intent(this, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                    putExtra(Notifier.EXTRA_SANDBOX_LOGS, true)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val crashed = NotificationCompat.Builder(this, CHANNEL_SANDBOX)
                .setSmallIcon(R.drawable.ic_stat_termfold)
                .setContentTitle(
                    getString(R.string.sandbox_notification_crashed_title, packageName),
                )
                .setContentText(
                    getString(R.string.sandbox_notification_crashed_body, slotLabel),
                )
                .setContentIntent(open)
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            NotificationManagerCompat.from(this).notify(notificationId(), crashed)
        }.onFailure { error ->
            SandboxLogStore.record(
                this,
                slot,
                packageName,
                "fallback",
                "crash notification failed: ${error.javaClass.simpleName}: " +
                    (error.message?.take(240) ?: ""),
            )
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_SANDBOX) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SANDBOX,
                getString(R.string.channel_sandbox),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_sandbox_desc)
                setShowBadge(false)
            },
        )
    }

    private fun notificationId(): Int = when (slot) {
        SandboxController.SLOT_P0 -> NOTIFICATION_P0
        else -> NOTIFICATION_P1
    }

    private val slotLabel: String
        get() = SandboxController.slotLabel(slot)

    /**
     * Guest code runs in this process, so a Java/Kotlin exception that escapes it is a slot crash.
     * The handler appends the thread, message and stack trace to the durable sandbox log before
     * delegating to Android's own handler (or killing the process when there is none), keeping the
     * normal crash/tombstone behaviour intact.
     */
    private fun installUncaughtExceptionLogger() {
        if (crashLoggerInstalled) return
        crashLoggerInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = error.stackTraceToString().take(8_000)
                SandboxLogStore.record(
                    this,
                    slot,
                    packageName,
                    "guest_crash",
                    "thread=${thread.name} ${error.javaClass.name}: " +
                        (error.message?.take(500) ?: "") + "\n" + trace,
                )
            }
            postCrashNotification()
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /**
     * Opens the visible slot window in this process. With [SandboxInstrumentation] installed the
     * platform creates the guest launcher Activity itself; the stub is only what the manifest
     * intent names. If instrumentation falls back, the stub's manual attach keeps a diagnostic
     * window. A blocked background-activity launch is logged and does not take down the slot, so
     * the CLI can still start it later or report the exact reason.
     */
    private fun launchStub(guest: SandboxGuest?) {
        if (guest == null) {
            SandboxLogStore.record(
                this,
                slot,
                packageName,
                "display",
                "fallback: no guest Activity to host",
            )
            return
        }
        val type = if (slot == SandboxController.SLOT_P0) {
            SandboxStubActivityP0::class.java
        } else {
            SandboxStubActivityP1::class.java
        }
        val intent = Intent(this, type).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
            putExtra(EXTRA_PACKAGE, packageName)
            putExtra(EXTRA_APK, apkPath)
        }
        runCatching { startActivity(intent) }
            .onSuccess {
                SandboxLogStore.record(
                    this,
                    slot,
                    packageName,
                    "display",
                    "opened ${type.simpleName}",
                )
            }
            .onFailure { error ->
                SandboxLogStore.record(
                    this,
                    slot,
                    packageName,
                    "display",
                    "fallback: could not open ${type.simpleName}: " +
                        "${error.javaClass.simpleName}" +
                        (error.message?.takeIf { it.isNotBlank() }
                            ?.let { ": ${it.take(240)}" }.orEmpty()),
                )
            }
    }

    private fun handle(message: Message) {
        val reply = Bundle()
        when (message.what) {
            MSG_STATUS -> {
                reply.putString(KEY_PACKAGE, packageName)
                reply.putString(KEY_HOOKS, hookSummary)
                reply.putBoolean(KEY_WINDOW, SandboxGuestHost.isAttached())
            }
            MSG_SCREENSHOT -> {
                // The guest is hosted in this same process, so its real window is available
                // without a cross-process display surface. The native hook is kept as a fallback
                // for an older runtime that still owns its own display.
                val frame = SandboxGuestHost.screenshot() ?: SandboxHooks.screenshot()
                if (frame == null || frame.isEmpty()) {
                    reply.putString(
                        KEY_ERROR,
                        "The guest window is not attached yet; open the slot and try again",
                    )
                } else {
                    reply.putByteArray(KEY_PNG, frame)
                }
            }
            MSG_INPUT -> {
                val action = message.data?.getString(KEY_ACTION).orEmpty()
                val args = message.data?.getString(KEY_ARGS) ?: "{}"
                val result = SandboxGuestHost.input(action, args) ?: SandboxHooks.input(action, args)
                if (result == null) {
                    reply.putString(
                        KEY_ERROR,
                        "The guest window is not attached yet; open the slot and try again",
                    )
                } else {
                    reply.putString(KEY_RESULT, result)
                }
            }
        }
        runCatching {
            message.replyTo?.send(Message.obtain(null, 0).apply { data = reply })
        }
    }

    companion object {
        const val EXTRA_APK = "sandbox.apk"
        const val EXTRA_PACKAGE = "sandbox.package"
        const val ACTION_STOP = "com.termfold.app.sandbox.STOP_SLOT"

        @Volatile
        private var active: SandboxSlotService? = null

        /**
         * Called by [SandboxInstrumentation.onException] for a lifecycle exception that the
         * platform may catch without killing the process. It replaces the running notification
         * with the crash/log variant; the uncaught handler calls the same method again harmlessly.
         */
        internal fun notifyGuestCrash() {
            active?.postCrashNotification()
        }

        private const val CHANNEL_SANDBOX = "sandbox_slots"
        private const val NOTIFICATION_P0 = 2101
        private const val NOTIFICATION_P1 = 2102

        const val MSG_STATUS = 1
        const val MSG_SCREENSHOT = 2
        const val MSG_INPUT = 3

        const val KEY_PACKAGE = "package"
        const val KEY_HOOKS = "hooks"
        const val KEY_WINDOW = "window"
        const val KEY_PNG = "png"
        const val KEY_ERROR = "error"
        const val KEY_RESULT = "result"
        const val KEY_ACTION = "action"
        const val KEY_ARGS = "args"
    }
}

/** Slot P0. Declared with `android:process=":sandbox_p0"` in the manifest. */
class SandboxSlotP0Service : SandboxSlotService() {
    override val slot: String = SandboxController.SLOT_P0
}

/** Slot P1. A second process, not a second service in P0. */
class SandboxSlotP1Service : SandboxSlotService() {
    override val slot: String = SandboxController.SLOT_P1
}

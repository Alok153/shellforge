package com.termfold.app.crash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.termfold.app.BuildConfig
import com.termfold.app.notify.Notifier

/**
 * Receives a crash from a debug build that has ShellForge's zero-ADB bridge injected.
 *
 * The bridge sends an explicit broadcast (package-scoped, no permission) after chaining the
 * app's previous uncaught-exception handler. The stack and logcat are small, so the write runs on
 * a short-lived worker via [goAsync]; the notification opens Settings → Android Testing & Debug.
 *
 * The receiver stays exported in release builds as well, because a signed Release ShellForge has
 * to accept reports from debug APKs (for example RailWake) built inside its own Linux home.
 * Security comes from the user's **Zero-ADB Crash Bridge** toggle, not from the APK's build type:
 * when the toggle is off, the broadcast is ignored before anything is read or written. Every
 * incoming string is capped at 64 KB, only this app's private crash inbox is written, and no
 * intent data is ever executed.
 */
class DebugCrashReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return

        val app = context.applicationContext
        // The Settings toggle owns the Gradle init script and its symlink. If it is off, the
        // bridge does not exist and the receiver must be silent even in a release APK.
        if (!runCatching { AndroidTestBridge.isEnabled(app) }.getOrDefault(false)) return

        val stack = intent.capped("stack_trace")
        if (stack.isBlank()) return

        val pending = goAsync()
        Thread({
            try {
                val report = DeviceCrash(
                    packageName = intent.capped("package_name"),
                    appVersion = intent.capped("app_version"),
                    timestamp = intent.getLongExtra("timestamp", System.currentTimeMillis()),
                    threadName = intent.capped("thread_name"),
                    stackTrace = stack,
                    logcat = intent.capped("own_logcat").ifBlank { intent.capped("logcat") },
                    receivedAt = System.currentTimeMillis(),
                )
                CrashReportStore.save(app, report)
                Notifier.notifyCrash(
                    context = app,
                    packageName = report.packageName,
                    appVersion = report.appVersion,
                    threadName = report.threadName,
                    stackTrace = report.stackTrace,
                )
            } catch (failure: Throwable) {
                Log.w(TAG, "Could not save the crash report", failure)
            } finally {
                pending.finish()
            }
        }, "shellforge-crash-inbox").start()
    }

    /**
     * Reads an extra as UTF-8 and keeps at most [MAX_FIELD_BYTES]. Truncating at a byte boundary can
     * split a multi-byte character; the replacement character that results is harmless in a crash
     * report and keeps the hard cap exact.
     */
    private fun Intent.capped(key: String): String {
        val value = getStringExtra(key) ?: return ""
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size <= MAX_FIELD_BYTES) return value
        return bytes.copyOf(MAX_FIELD_BYTES).toString(Charsets.UTF_8)
    }

    companion object {
        private const val TAG = "DebugCrashReceiver"
        private const val MAX_FIELD_BYTES = 64 * 1024
        val ACTION: String get() = BuildConfig.APPLICATION_ID + ".DEBUG_CRASH_REPORT"
    }
}

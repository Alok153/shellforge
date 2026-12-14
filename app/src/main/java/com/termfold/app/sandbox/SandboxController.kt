package com.termfold.app.sandbox

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import java.io.File

/**
 * Starts and stops the two isolated process slots.
 *
 * This is deliberately a small, honest controller: the slots are real Android processes in the
 * same app UID but with their own process state. The bundled ARM64 runtime in [SandboxHooks]
 * installs the native I/O redirects and crash breadcrumbs; the Kotlin layer then loads the guest
 * classes/resources. If the library is missing or the device is not ARM64, the slot still opens,
 * logs, and can be killed, and the UI labels that mode "isolated preview" rather than pretending
 * the app's code runs.
 */
object SandboxController {

    const val SLOT_P0 = ":sandbox_p0"
    const val SLOT_P1 = ":sandbox_p1"
    val slots = listOf(SLOT_P0, SLOT_P1)

    /** Below this the experimental slots are likely to make the whole device crawl. */
    const val LOW_RAM_BYTES = 8L * 1024 * 1024 * 1024

    fun totalRamBytes(context: Context): Long {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return 0L
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return if (info.totalMem > 0) info.totalMem else fallbackTotalRam()
    }

    fun isLowRam(context: Context): Boolean {
        val total = totalRamBytes(context)
        return total in 1 until LOW_RAM_BYTES
    }

    fun start(context: Context, slot: String, apkPath: String, packageName: String): Result<Unit> =
        runCatching {
            require(slot in slots) { "Unknown sandbox slot $slot" }
            require(File(apkPath).isFile) { "The selected APK is no longer readable" }
            val type = when (slot) {
                SLOT_P0 -> SandboxSlotP0Service::class.java
                else -> SandboxSlotP1Service::class.java
            }
            val intent = Intent(context, type)
                .putExtra(SandboxSlotService.EXTRA_APK, apkPath)
                .putExtra(SandboxSlotService.EXTRA_PACKAGE, packageName)
            // The CLI/MCP can launch a slot while ShellForge is not visible, so use the
            // foreground-service entry point; the slot calls startForeground immediately.
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

    fun stop(context: Context, slot: String) {
        val type = when (slot) {
            SLOT_P0 -> SandboxSlotP0Service::class.java
            SLOT_P1 -> SandboxSlotP1Service::class.java
            else -> return
        }
        runCatching { context.stopService(Intent(context, type)) }
    }

    fun stopAll(context: Context) {
        slots.forEach { stop(context, it) }
    }

    fun slotLabel(slot: String): String = when (slot) {
        SLOT_P0 -> "P0"
        SLOT_P1 -> "P1"
        else -> slot
    }

    /** Shared-memory fallback used only when ActivityManager gives no answer (e.g. in tests). */
    private fun fallbackTotalRam(): Long = runCatching {
        File("/proc/meminfo").readLines()
            .firstOrNull { it.startsWith("MemTotal:") }
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.getOrNull(1)
            ?.toLongOrNull()
            ?.times(1024L)
    }.getOrNull() ?: 0L
}

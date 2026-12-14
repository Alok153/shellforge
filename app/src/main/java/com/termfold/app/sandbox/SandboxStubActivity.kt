package com.termfold.app.sandbox

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import com.termfold.app.MainActivity
import com.termfold.app.notify.Notifier
import java.io.File

/**
 * The real, visible Activity for one sandbox slot.
 *
 * It is declared with `android:process=":sandbox_pN"`, so it shares a process with
 * [SandboxSlotService] and with the [SandboxGuest] prepared by [SandboxVirtualization]. The
 * guest's launcher Activity is not registered in Android's manifest, so it cannot be started by
 * the system. Instead, [SandboxGuestHost] instantiates it with the guest class loader, attaches
 * it to this Activity's real window token, and adds its decor view to [container]. The stub then
 * forwards lifecycle and back events, while the system still sees one ordinary, non-exported
 * Activity that owns the task and the window.
 *
 * If the guest could not be prepared, the Activity shows a short diagnostic card instead of
 * crashing or finishing immediately. That keeps screenshot/input responsive and leaves the exact
 * reason in `~/.shellforge/crashes/sandbox/events.jsonl`.
 */
abstract class SandboxStubActivity : Activity() {

    /** `:sandbox_p0` or `:sandbox_p1`; subclasses match the service process. */
    abstract val slot: String

    private lateinit var container: FrameLayout
    private var guestAttached = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(container)

        val guest = SandboxVirtualization.current
        if (guest == null) {
            recoverMissingGuest()
            return
        }
        guestAttached = SandboxGuestHost.attach(this, container, guest, savedInstanceState)
        if (!guestAttached) {
            showUnavailable("The guest window could not be attached. Check the sandbox event log.")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) {
                if (!SandboxGuestHost.back()) {
                    finish()
                }
            }
        }
        SandboxLogStore.record(
            this,
            slotName,
            slotPackage,
            "display",
            if (guestAttached) "ok ${guest.launcherName} is visible" else "fallback: guest not attached",
        )
    }

    override fun onResume() {
        super.onResume()
        if (guestAttached) SandboxGuestHost.resume()
    }

    override fun onPause() {
        if (guestAttached) SandboxGuestHost.pause()
        super.onPause()
    }

    override fun onDestroy() {
        if (guestAttached) SandboxGuestHost.detach(this)
        guestAttached = false
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (guestAttached && SandboxGuestHost.back()) return
        super.onBackPressed()
    }

    /** Used by the slot service to report which package this window belongs to. */
    private val slotPackage: String
        get() = SandboxVirtualization.current?.packageName
            ?: intent?.getStringExtra(SandboxSlotService.EXTRA_PACKAGE).orEmpty()

    private val slotName: String
        get() = SandboxVirtualization.current?.slot ?: slot

    /**
     * A stub can be opened from a notification after the slot process lost its prepared guest.
     * Instead of leaving a dead "not prepared" window, prepare from the staged APK carried by the
     * intent. If the newest event is a crash, do not re-run guest code: open the event log so the
     * failure is visible immediately.
     */
    private fun recoverMissingGuest() {
        val pkg = slotPackage.ifBlank { "unknown" }
        val apk = intent?.getStringExtra(SandboxSlotService.EXTRA_APK).orEmpty()
        if (SandboxLogStore.lastRunCrashed(this, slotName, pkg)) {
            SandboxLogStore.record(
                this,
                slotName,
                pkg,
                "display",
                "fallback: refusing to reopen a crashed guest; opening sandbox events",
            )
            openLogs()
            return
        }
        if (apk.isBlank() || !File(apk).isFile) {
            SandboxLogStore.record(
                this,
                slotName,
                pkg,
                "display",
                "fallback: stub opened without a prepared guest or staged APK; opening events",
            )
            openLogs()
            return
        }
        showUnavailable("Preparing the guest Activity…")
        SandboxLogStore.record(
            this,
            slotName,
            pkg,
            "display",
            "fallback: stub opened before virtualization; preparing $apk",
        )
        val prepared = runCatching {
            SandboxVirtualization.install(this, slotName, apk, pkg).guest
        }.getOrNull()
        if (prepared == null) {
            SandboxLogStore.record(
                this,
                slotName,
                pkg,
                "display",
                "fallback: on-demand preparation failed; opening sandbox events",
            )
            openLogs()
            return
        }
        container.removeAllViews()
        guestAttached = SandboxGuestHost.attach(this, container, prepared, null)
        if (!guestAttached) {
            showUnavailable("The guest window could not be attached. Check the sandbox event log.")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) {
                if (!SandboxGuestHost.back()) {
                    finish()
                }
            }
        }
        SandboxLogStore.record(
            this,
            slotName,
            slotPackage,
            "display",
            "ok ${prepared.launcherName} is visible after on-demand preparation",
        )
    }

    private fun openLogs() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
            putExtra(Notifier.EXTRA_SANDBOX_LOGS, true)
        }
        runCatching { startActivity(intent) }
        finish()
    }

    private fun showUnavailable(message: String) {
        Log.w("SandboxStubActivity", message)
        val view = TextView(this).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(48, 48, 48, 48)
            gravity = android.view.Gravity.CENTER
        }
        container.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        container.visibility = View.VISIBLE
    }
}

/** Slot P0's window. Declared with `android:process=":sandbox_p0"` in the manifest. */
class SandboxStubActivityP0 : SandboxStubActivity() {
    override val slot: String = SandboxController.SLOT_P0
}

/** Slot P1's window. A separate process, not a second Activity in the P0 process. */
class SandboxStubActivityP1 : SandboxStubActivity() {
    override val slot: String = SandboxController.SLOT_P1
}

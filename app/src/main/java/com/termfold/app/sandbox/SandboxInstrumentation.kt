package com.termfold.app.sandbox

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.PersistableBundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent

/**
 * Delegating [Instrumentation] that lets Android launch the guest's own launcher Activity.
 *
 * `ActivityThread.performLaunchActivity()` is the only code path that can create a real
 * `ActivityClientRecord`, call `Activity.attach(...)` with the correct token and let the window
 * manager add the guest decor. Its first step is
 * `mInstrumentation.newActivity(classLoader, className, intent)`. When the system asks for one of
 * the slot's manifest stubs, this wrapper returns an instance of the guest launcher class instead.
 *
 * The rest of the launch (attach, theme, onCreate, start, resume, decor-add) then runs in the
 * platform exactly as it does for an installed app. Before `onCreate`, [prepare] swaps the
 * activity's resources, theme, class loader, application and manifest info to the guest values,
 * because `performLaunchActivity()` still used the stub's `ActivityInfo` for attach.
 *
 * Every override delegates to the previous instrumentation. Only the stub class name and the
 * specific guest instance are intercepted, so unrelated framework work in the slot process keeps
 * its normal behaviour. A failure returns the stub so [SandboxStubActivity]'s manual fallback can
 * still open a diagnostic window.
 */
internal class SandboxInstrumentation(
    internal val delegate: Instrumentation,
    private val guest: SandboxGuest,
) : Instrumentation() {

    @Volatile
    private var hosted: Activity? = null

    override fun newActivity(cl: ClassLoader?, className: String?, intent: Intent?): Activity {
        if (className != SandboxStubActivityP0::class.java.name &&
            className != SandboxStubActivityP1::class.java.name
        ) {
            return delegate.newActivity(cl, className, intent)
        }
        return runCatching {
            val type = Class.forName(guest.launcherName, true, guest.loader)
                .asSubclass(Activity::class.java)
            val activity = type.getDeclaredConstructor()
                .apply { isAccessible = true }
                .newInstance()
            hosted = activity
            log(
                "activity",
                "ok instrumented launch ${guest.launcherName} for " +
                    (className ?: "stub") + " via ${guest.loader.javaClass.simpleName}",
            )
            activity
        }.getOrElse { error ->
            log(
                "activity",
                "fallback: instrumented launch of ${guest.launcherName} failed: ${describe(error)}",
            )
            hosted = null
            delegate.newActivity(cl, className, intent)
        }
    }

    override fun callActivityOnCreate(activity: Activity, icicle: Bundle?) {
        prepare(activity)
        delegate.callActivityOnCreate(activity, icicle)
    }

    override fun callActivityOnCreate(
        activity: Activity,
        icicle: Bundle?,
        persistentState: PersistableBundle?,
    ) {
        prepare(activity)
        delegate.callActivityOnCreate(activity, icicle, persistentState)
    }

    override fun callActivityOnPostCreate(activity: Activity, icicle: Bundle?) {
        delegate.callActivityOnPostCreate(activity, icicle)
    }

    override fun callActivityOnPostCreate(
        activity: Activity,
        icicle: Bundle?,
        persistentState: PersistableBundle?,
    ) {
        delegate.callActivityOnPostCreate(activity, icicle, persistentState)
    }

    override fun callActivityOnStart(activity: Activity) {
        delegate.callActivityOnStart(activity)
    }

    override fun callActivityOnRestart(activity: Activity) {
        delegate.callActivityOnRestart(activity)
    }

    override fun callActivityOnResume(activity: Activity) {
        delegate.callActivityOnResume(activity)
    }

    override fun callActivityOnPause(activity: Activity) {
        delegate.callActivityOnPause(activity)
    }

    override fun callActivityOnStop(activity: Activity) {
        delegate.callActivityOnStop(activity)
    }

    override fun callActivityOnDestroy(activity: Activity) {
        if (activity === hosted) {
            hosted = null
            SandboxGuestHost.unregister(activity)
        }
        delegate.callActivityOnDestroy(activity)
    }

    override fun callActivityOnNewIntent(activity: Activity, intent: Intent?) {
        delegate.callActivityOnNewIntent(activity, intent)
    }

    override fun callActivityOnRestoreInstanceState(activity: Activity, savedInstanceState: Bundle) {
        delegate.callActivityOnRestoreInstanceState(activity, savedInstanceState)
    }

    override fun callActivityOnRestoreInstanceState(
        activity: Activity,
        savedInstanceState: Bundle?,
        persistentState: PersistableBundle?,
    ) {
        delegate.callActivityOnRestoreInstanceState(activity, savedInstanceState, persistentState)
    }

    override fun callActivityOnSaveInstanceState(activity: Activity, outState: Bundle) {
        delegate.callActivityOnSaveInstanceState(activity, outState)
    }

    override fun callActivityOnSaveInstanceState(
        activity: Activity,
        outState: Bundle,
        outPersistentState: PersistableBundle,
    ) {
        delegate.callActivityOnSaveInstanceState(activity, outState, outPersistentState)
    }

    override fun callActivityOnUserLeaving(activity: Activity) {
        delegate.callActivityOnUserLeaving(activity)
    }

    override fun onException(obj: Any?, e: Throwable?): Boolean {
        val error = e ?: runCatching {
            IllegalStateException("ActivityThread reported an exception without a Throwable")
        }.getOrThrow()
        val activity = obj as? Activity
        val detail = buildString {
            append("activity=").append(activity?.javaClass?.name ?: obj?.javaClass?.name ?: "unknown")
            append(" ").append(describe(error))
            append("\n")
            append(error.stackTraceToString().take(6_000))
        }
        log("guest_crash", detail)
        // ActivityThread may catch a lifecycle exception without killing this process. Replace
        // the running notification now so tapping it opens the event log, not the dead window.
        SandboxSlotService.notifyGuestCrash()
        return runCatching { delegate.onException(obj, e) }.getOrDefault(false)
    }

    override fun sendKeySync(event: KeyEvent?) = delegate.sendKeySync(event)

    override fun sendPointerSync(event: MotionEvent?) = delegate.sendPointerSync(event)

    /**
     * Replaces the activity's context-facing state after `attach()` but before
     * `Activity.onCreate()`. `ActivityThread` already created the window with the real token;
     * only the resources/theme/application/class loader still point at ShellForge's stub.
     */
    private fun prepare(activity: Activity?) {
        if (activity == null || activity !== hosted) return
        // AppOps/Binder identity must look like ShellForge before guest onCreate touches a system
        // service. This patches the ContextImpl chain beneath the activity; the guest-visible
        // getPackageName()/ApplicationInfo stay pointed at the staged APK.
        runCatching { SandboxSystemServiceHooks.ensureHostIdentity(activity, guest) }
            .onFailure { log("identity", "fallback: ${describe(it)}") }
        // Register the screenshot/input target first: even if one optional field below fails,
        // the service can still capture and drive the platform-attached guest window.
        SandboxGuestHost.registerHosted(activity, guest)
        runCatching {
            val base = activity.baseContext
                ?: error("Activity has no base context")
            val theme = themeFor(guest)
            val guestContext = SandboxGuestContext(base, guest, theme)

            // ContextWrapper.mBase feeds getClassLoader/getPackageName; ContextThemeWrapper's
            // mResources/mTheme feed XML and Compose inflation. Both must point at the guest,
            // otherwise AppCompat/Compose would load against ShellForge's own APK.
            setField(activity, "mBase", guestContext)
            setField(activity, "mResources", guest.resources)
            setField(activity, "mTheme", null)
            setField(activity, "mThemeResource", theme)
            setField(activity, "mApplication", guest.application)
            setField(activity, "mActivityInfo", guest.activityInfo)
            setField(activity, "mClassLoader", guest.loader)
            val title = runCatching {
                guest.activityInfo.loadLabel(guest.context.packageManager)
            }.getOrDefault(guest.packageName)
            setField(activity, "mTitle", title)
            setField(
                activity,
                "mComponent",
                ComponentName(guest.packageName, guest.launcherName),
            )
            setField(
                activity,
                "mIntent",
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(guest.packageName, guest.launcherName),
            )

            val appliedTheme = runCatching {
                activity.setTheme(theme)
                theme
            }.getOrElse { error ->
                // The guest may declare a theme that only exists in its own resources and a
                // malformed/obfuscated APK can make applyStyle throw. A platform NoActionBar
                // theme keeps the window creatable; the exact failure stays in the log.
                val fallback = android.R.style.Theme_DeviceDefault_NoActionBar
                setField(activity, "mThemeResource", fallback)
                runCatching { activity.setTheme(fallback) }
                log(
                    "activity",
                    "fallback: guest theme $theme failed (${describe(error)}); " +
                        "using platform theme $fallback",
                )
                fallback
            }
            log(
                "activity",
                "ok guest context resources=${guest.resources.javaClass.simpleName} " +
                    "theme=$appliedTheme application=${guest.application.javaClass.name} " +
                    "classloader=${guest.loader.javaClass.simpleName}",
            )
        }.onFailure { error ->
            log("activity", "fallback: guest Activity preparation failed: ${describe(error)}")
            runCatching {
                SandboxLogStore.record(
                    guest.context,
                    guest.slot,
                    guest.packageName,
                    "activity",
                    "fallback stack: " + error.stackTraceToString().lineSequence()
                        .take(12).joinToString(" | "),
                )
            }
        }
    }

    private fun themeFor(guest: SandboxGuest): Int {
        guest.activityInfo.theme.takeIf { it != 0 }?.let { return it }
        guest.applicationInfo.theme.takeIf { it != 0 }?.let { return it }
        // The guest may leave theme=0; the stub's ShellForge theme must never leak in. A platform
        // NoActionBar theme is always resolvable and keeps AppCompat/Compose from crashing.
        return android.R.style.Theme_DeviceDefault_NoActionBar
    }

    private fun setField(target: Any, name: String, value: Any?) {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            val field = runCatching { type.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                field.set(target, value)
                return
            }
            type = type.superclass
        }
    }

    private fun copyState(from: Instrumentation) {
        listOf(
            "mThread",
            "mMessageQueue",
            "mInstrContext",
            "mAppContext",
            "mComponent",
            "mWatcher",
            "mUiAutomationConnection",
        ).forEach { name ->
            runCatching { copyField(from, name) }
        }
    }

    private fun copyField(from: Instrumentation, name: String) {
        val field = Instrumentation::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }
        field.set(this, field.get(from))
    }

    private fun log(stage: String, message: String) {
        Log.i(TAG, "[$stage] $message")
        runCatching {
            SandboxLogStore.record(guest.context, guest.slot, guest.packageName, stage, message)
        }
    }

    private fun describe(error: Throwable): String = buildString {
        append(error.javaClass.name)
        error.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(300)) }
        val cause = error.cause
        if (cause != null && cause !== error) {
            append(" <- ").append(cause.javaClass.name)
            cause.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(200)) }
        }
    }

    companion object {
        private const val TAG = "SandboxInstrumentation"

        @Volatile
        private var current: SandboxInstrumentation? = null

        /**
         * Installs the wrapper into `ActivityThread.mInstrumentation`. Safe to call repeatedly:
         * a previous wrapper for the same guest is left in place, and a wrapper from another
         * guest is unwrapped to its delegate first.
         */
        @Suppress("PrivateApi", "DiscouragedPrivateApi")
        fun install(guest: SandboxGuest): String {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null)
                ?: error("ActivityThread.currentActivityThread() returned null")
            val field = threadClass.getDeclaredField("mInstrumentation").apply {
                isAccessible = true
            }
            val previous = field.get(thread) as? Instrumentation
                ?: Instrumentation()
            if (previous is SandboxInstrumentation && previous.guest === guest) {
                current = previous
                return "ok already wrapped (${previous.delegate.javaClass.name})"
            }
            val delegate = (previous as? SandboxInstrumentation)?.delegate ?: previous
            val wrapper = SandboxInstrumentation(delegate, guest).apply {
                copyState(delegate)
            }
            field.set(thread, wrapper)
            current = wrapper
            return "ok ${delegate.javaClass.name} -> ${wrapper.javaClass.name}"
        }

        fun isInstalled(): Boolean = current != null
    }
}

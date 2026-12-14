package com.termfold.app.sandbox

import android.app.Activity
import android.os.Build
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method

/**
 * Hidden-API exemption for the slot process.
 *
 * A guest Activity needs framework internals (`ActivityThread.mInstrumentation`,
 * `Activity.attach`, `IActivityManagerSingleton`, private `Activity` fields) that Android's
 * non-SDK interface filter normally hides. [HiddenApiBypass] is the maintained, process-local
 * switch for exactly this: it teaches ART's reflection filter about the caller instead of
 * relying on `VMRuntime.setHiddenApiExemptions`, which Android 17 no longer exposes.
 *
 * It runs once, only inside `:sandbox_p0` / `:sandbox_p1`. Any failure is returned as a
 * [Result] and logged by [SandboxVirtualization]; no caller is allowed to crash the slot.
 */
internal object SandboxHiddenApi {

    @Volatile
    private var applied: Result<String>? = null

    @Synchronized
    fun exempt(): Result<String> {
        applied?.let { return it }
        val result = runCatching {
            // An empty prefix exempts every framework member; "L" is the dex descriptor prefix
            // used by older HiddenApiBypass releases that only accept class prefixes.
            HiddenApiBypass.addHiddenApiExemptions("")
            HiddenApiBypass.addHiddenApiExemptions("L")
            "ok via HiddenApiBypass sdk=${Build.VERSION.SDK_INT}"
        }
        applied = result
        return result
    }

    /**
     * `Activity`'s declared methods, retried through [HiddenApiBypass] when the normal reflection
     * list is filtered or empty. This is the guarded fallback used by [SandboxGuestHost] before
     * it gives up on the manual attach path.
     */
    fun activityMethods(): List<Method>? {
        val direct = runCatching { Activity::class.java.declaredMethods }.getOrNull()
        if (direct != null && direct.any { it.name == "attach" }) return direct.toList()
        return runCatching {
            HiddenApiBypass.getDeclaredMethods(Activity::class.java).filterIsInstance<Method>()
        }.getOrNull()
    }
}

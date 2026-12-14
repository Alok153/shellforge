package com.termfold.app.sandbox

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Handler
import android.util.Log
import dalvik.system.PathClassLoader
import java.io.File

/**
 * The Java/Kotlin half of the experimental virtualization layer.
 *
 * It runs only inside a `:sandbox_pN` service process, after [SandboxHooks.nativeStart] has put
 * the native PLT/GOT hooks in place. It prepares everything a guest Activity needs: a read-only
 * APK, extracted ARM64 JNI libraries, a [PathClassLoader] with a `librarySearchPath`, guest
 * Resources and a guest Application. The manifest's launcher Activity is resolved here and
 * [SandboxStubActivity] instantiates it on the UI thread.
 *
 * Every stage is deliberately independent and wrapped in its own try/catch: a private field that
 * changed on Android 17 produces a `fallback` event and leaves the slot alive, never crashes
 * ShellForge or the slot. The event log records the SDK level, so a device test immediately shows
 * which hook needs attention.
 */
object SandboxVirtualization {

    private const val TAG = "SandboxVirtualization"

    @Volatile
    var current: SandboxGuest? = null
        private set

    data class Result(val summary: String, val guest: SandboxGuest?)

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    fun install(
        context: Context,
        slot: String,
        apkPath: String,
        packageName: String,
    ): Result {
        val outcomes = linkedMapOf<String, String>()

        fun record(stage: String, message: String) {
            outcomes[stage] = message
            runCatching { SandboxLogStore.record(context, slot, packageName, stage, message) }
            Log.i(TAG, "[$stage] $message")
        }

        fun fallback(stage: String, error: Throwable) {
            val detail = error.javaClass.simpleName +
                (error.message?.takeIf { it.isNotBlank() }?.let { ": ${it.take(240)}" }.orEmpty())
            record(stage, "fallback: $detail")
        }

        // Safer DCL: the APK must be read-only before any loader sees it. This is repeated here
        // even though SandboxApkReader already hardened the copy, because a guest can be launched
        // from a path restored from selected.json after a process restart.
        val apkFile = File(apkPath)
        val readOnly = runCatching { SandboxApkReader.hardenReadOnly(apkFile) }
            .onFailure { fallback("classloader", it) }
            .getOrDefault(false)
        record(
            "apk",
            "read-only=$readOnly ${apkFile.length()} bytes at $apkPath",
        )

        SandboxHiddenApi.exempt()
            .onSuccess { record("hidden_api", it) }
            .onFailure { fallback("hidden_api", it) }

        // 1. Guest native libraries. These must be extracted before PathClassLoader is built so
        // the loader can resolve System.loadLibrary calls made by classes loaded from the APK.
        val nativeLibraryDir = try {
            SandboxGuestExtractor.extractNativeLibraries(context, slot, packageName, apkPath).also {
                record(
                    "native_libs",
                    if (it == null) "none declared" else "ok ${it.path}",
                )
            }
        } catch (error: Throwable) {
            fallback("native_libs", error)
            null
        }

        // 2. Guest class loader. Passing librarySearchPath is what makes ARM64 apps with JNI
        // libraries (for example com.akn.img2svg) work without installing their APK.
        //
        // The parent must be the framework boot loader, never ShellForge's own PathClassLoader.
        // With the app loader as parent, a guest that ships its own Jetpack Compose fails while
        // resolving a method that only exists in its own androidx version because the class was
        // already found in ShellForge's R8-minified base.apk. A BootClassLoader parent shares only
        // java.* / android.* framework types, so every androidx/Kotlin/third-party class comes
        // from selected.apk and cannot collide with the host app.
        val loader = try {
            val frameworkParent = ClassLoader.getSystemClassLoader().parent
                ?: ClassLoader::class.java.classLoader
                ?: ClassLoader.getSystemClassLoader()
            val value = if (nativeLibraryDir != null) {
                PathClassLoader(apkPath, nativeLibraryDir.absolutePath, frameworkParent)
            } else {
                PathClassLoader(apkPath, frameworkParent)
            }
            record(
                "classloader",
                "ok PathClassLoader sdk=${android.os.Build.VERSION.SDK_INT} " +
                    "native=${nativeLibraryDir?.absolutePath ?: "none"} " +
                    "parent=${frameworkParent.javaClass.name}",
            )
            value
        } catch (error: Throwable) {
            fallback("classloader", error)
            null
        }

        // 3. Guest resources. addAssetPath is hidden but present on current releases; if it is
        // blocked, the class loader and Application path can still be attempted.
        var assets: AssetManager? = null
        var guestResources: Resources? = null
        try {
            val value = AssetManager::class.java.getDeclaredConstructor().apply {
                isAccessible = true
            }.newInstance()
            val addAssetPath = AssetManager::class.java.getDeclaredMethod(
                "addAssetPath",
                String::class.java,
            ).apply { isAccessible = true }
            val cookie = addAssetPath.invoke(value, apkPath)
            if (cookie !is Int || cookie == 0) error("addAssetPath returned $cookie")
            assets = value
            guestResources = Resources(
                value,
                context.resources.displayMetrics,
                context.resources.configuration,
            )
            record("resources", "ok assetCookie=$cookie")
        } catch (error: Throwable) {
            fallback("resources", error)
        }

        // 4. Manifest launcher + guest Application. This is the last preparation step and the
        // only one that runs guest code; the Activity itself is created by the stub on main.
        var guest: SandboxGuest? = null
        var systemServices = false
        if (loader != null && guestResources != null && assets != null) {
            try {
                val dataDir = SandboxGuestPaths.dataDir(context, slot, packageName)
                val manifest = SandboxGuestManifests.resolve(
                    context,
                    apkPath,
                    assets,
                    guestResources,
                    nativeLibraryDir,
                    dataDir,
                )
                val prepared = SandboxGuest(
                    context = context,
                    slot = slot,
                    packageName = packageName,
                    apkPath = apkPath,
                    slotRoot = SandboxGuestPaths.slotRoot(context, slot, packageName),
                    dataDir = dataDir,
                    loader = loader,
                    resources = guestResources,
                    assets = assets,
                    applicationInfo = manifest.applicationInfo,
                    activityInfo = manifest.activityInfo,
                    launcherName = manifest.launcherName,
                    nativeLibraryDir = nativeLibraryDir,
                )
                val appContext = SandboxGuestContext(
                    context,
                    prepared,
                    manifest.applicationInfo.theme,
                )
                val applicationClassName = manifest.applicationInfo.className
                    ?.takeIf { it.isNotBlank() }
                    ?: Application::class.java.name
                val app = try {
                    Instrumentation.newApplication(
                        Class.forName(applicationClassName, true, loader)
                            .asSubclass(Application::class.java),
                        appContext,
                    )
                } catch (error: Throwable) {
                    fallback("launch", error)
                    Instrumentation.newApplication(Application::class.java, appContext)
                }
                prepared.application = app
                // System-service proxies must exist before the guest's Application.onCreate().
                // AlarmScheduler-style apps create their notification channels there, and the
                // system rejects the guest package because it is not installed under our UID.
                try {
                    val detail = SandboxSystemServiceHooks.install(context, prepared)
                    systemServices = true
                    record("system_services", detail)
                } catch (error: Throwable) {
                    fallback("system_services", error)
                    runCatching {
                        SandboxLogStore.record(
                            context,
                            slot,
                            packageName,
                            "system_services",
                            "fallback stack: " + error.stackTraceToString().lineSequence()
                                .take(12).joinToString(" | "),
                        )
                    }
                }
                try {
                    app.onCreate()
                    record("launch", "ok Application.onCreate for $applicationClassName")
                } catch (error: Throwable) {
                    fallback("launch", error)
                }
                record(
                    "activity",
                    "resolved launcher ${manifest.launcherName} " +
                        "theme=${manifest.activityInfo.theme}",
                )
                guest = prepared
            } catch (error: Throwable) {
                fallback("activity", error)
            }
        } else {
            record("activity", "fallback: no class loader/resources for a guest Activity")
        }

        // 5. Instrumentation wrapper. This is the launch path: ActivityThread will ask for the
        // stub class, receive the guest launcher Activity, and perform the real attach itself.
        var instrumentation = false
        if (guest != null) {
            try {
                val detail = SandboxInstrumentation.install(guest)
                instrumentation = true
                record("instrumentation", detail)
            } catch (error: Throwable) {
                fallback("instrumentation", error)
                runCatching {
                    SandboxLogStore.record(
                        context,
                        slot,
                        packageName,
                        "instrumentation",
                        "fallback stack: " + error.stackTraceToString().lineSequence()
                            .take(12).joinToString(" | "),
                    )
                }
            }
        } else {
            record("instrumentation", "fallback: no guest Activity to launch")
        }

        // 6. ActivityThread hook: keep the existing Handler callback delegation as a diagnostic
        // and as a safety net for releases that change the instrumentation field.
        var activityThreadHook = false
        try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null)
            requireNotNull(currentThread) { "ActivityThread.currentActivityThread() returned null" }
            val handler = activityThreadClass.getDeclaredField("mH").run {
                isAccessible = true
                get(currentThread) as? Handler
            }
            requireNotNull(handler) { "ActivityThread.mH is not a Handler" }
            val callbackField = Handler::class.java.getDeclaredField("mCallback").apply {
                isAccessible = true
            }
            val previous = callbackField.get(handler) as? Handler.Callback
            callbackField.set(handler, Handler.Callback { message ->
                runCatching { previous?.handleMessage(message) == true }.getOrDefault(false)
            })
            activityThreadHook = true
            record(
                "activity_thread",
                "ok mH callback wrapped (previous=${previous?.javaClass?.name ?: "none"})",
            )
        } catch (error: Throwable) {
            fallback("activity_thread", error)
        }

        // 7. System-service binder identity is handled by SandboxSystemServiceHooks above, before
        // Application.onCreate(). In particular it owns the IActivityManager singleton now, so the
        // older package-blind proxy is intentionally no longer installed here.

        current = guest
        val summary = buildString {
            append("virtualization")
            append("; classloader=").append(if (loader != null) "ok" else "fallback")
            append(" resources=").append(if (guestResources != null) "ok" else "fallback")
            append(" application=").append(if (guest != null) "ok" else "fallback")
            append(" instrumentation=").append(if (instrumentation) "ok" else "fallback")
            append(" activity_thread=").append(if (activityThreadHook) "ok" else "fallback")
            append(" system_services=").append(if (systemServices) "ok" else "fallback")
            append(" activity=").append(if (guest != null) "ready" else "fallback")
        }
        record("summary", summary)
        return Result(summary, guest)
    }
}

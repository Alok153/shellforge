package com.termfold.app.sandbox

/**
 * The native hook layer used by a `:sandbox_pN` process.
 *
 * The ARM64 runtime is built from `app/src/main/cpp/` with CMake and ByteHook. It installs
 * PLT/GOT hooks for the guest package's storage paths, a native crash breadcrumb handler and
 * the JNI entry points below. The Java/Kotlin half ([SandboxVirtualization]) then loads the
 * guest APK with a `PathClassLoader`, builds guest `Resources`, and cautiously wraps
 * `ActivityThread` and `IActivityManager`.
 *
 * The library is loaded defensively: a build for another ABI, a blocked `dlopen`, or a future
 * Android change falls back to an isolated preview instead of crashing the app. Every stage is
 * written to `~/.shellforge/crashes/sandbox/events.jsonl`. See docs/SANDBOX.md.
 */
sealed interface HookStatus {
    data class Ready(
        val version: String,
        val started: Boolean,
        val detail: String,
    ) : HookStatus

    data class Fallback(val reason: String) : HookStatus {
        val message: String get() = "native hooks unavailable ($reason); running isolated preview only"
    }
}

object SandboxHooks {

    const val LIBRARY = "shellforge_sandbox"

    @Volatile
    private var loadedVersion: String? = null

    @Volatile
    private var hooksReady = false

    @Volatile
    private var logger: ((String, String) -> Unit)? = null

    /**
     * Installs the slot's durable log sink. The native runtime calls [logFromNative] for guest
     * stdout/stderr, breadcrumbs and uncaught exceptions, so those arrive in
     * `~/.shellforge/crashes/sandbox/events.jsonl` even when no UI is attached.
     */
    fun installLogger(sink: (stage: String, message: String) -> Unit) {
        logger = sink
    }

    /** Entry point for the native hook runtime. Never throws into a JNI callback. */
    @JvmStatic
    fun logFromNative(stage: String, message: String) {
        runCatching { logger?.invoke(stage.take(40), message.take(4_000)) }
    }

    /**
     * Called inside a `:sandbox_pN` process only, never on the UI path. Loads the library and asks
     * it to start the guest APK. A library that only exports `nativeVersion` reports
     * `started=false` and remains a preview rather than pretending the APK is running.
     */
    fun open(apkPath: String, packageName: String): HookStatus {
        val loaded = load()
        if (loaded is HookStatus.Fallback) return loaded
        val version = (loaded as HookStatus.Ready).version
        return try {
            val started = nativeStart(apkPath, packageName)
            hooksReady = started
            HookStatus.Ready(
                version = version,
                started = started,
                detail = if (started) {
                    "ByteHook I/O redirects, signal breadcrumbs and JNI runtime installed"
                } else {
                    "library loaded but nativeStart returned false"
                },
            )
        } catch (error: Throwable) {
            // A library built for another platform, or one that predates the start entry point.
            // The slot stays alive as an isolated preview and the user sees the reason.
            loadedVersion = null
            hooksReady = false
            HookStatus.Fallback(
                "nativeStart " + error.javaClass.simpleName + error.message
                    ?.takeIf { it.isNotBlank() }
                    ?.let { ": ${it.take(160)}" }
                    .orEmpty(),
            )
        }
    }

    /** Called inside a `:sandbox_pN` process only, never on the UI path. */
    fun load(): HookStatus = try {
        System.loadLibrary(LIBRARY)
        val version = runCatching { nativeVersion() }.getOrNull().orEmpty()
        loadedVersion = version.ifBlank { "unknown" }
        HookStatus.Ready(loadedVersion!!, started = false, detail = "library loaded")
    } catch (error: Throwable) {
        // UnsatisfiedLinkError on a missing library, SecurityException on a blocked load, and any
        // platform-specific failure all end up here. The caller logs it and keeps going.
        HookStatus.Fallback(
            error.javaClass.simpleName + error.message
                ?.takeIf { it.isNotBlank() }
                ?.let { ": ${it.take(160)}" }
                .orEmpty(),
        )
    }

    /**
     * A PNG frame from the native runtime, or null when it owns no display surface. The hosted
     * guest window in [SandboxGuestHost] is the primary screenshot path; this is kept as a
     * fallback for an older runtime.
     */
    fun screenshot(): ByteArray? =
        if (!hooksReady) null else runCatching { nativeScreenshot() }.getOrNull()

    /**
     * Forwards one interaction to the native runtime (tap, swipe, text, back, home, enter,
     * keyevent) and returns its JSON result. The hosted guest path is preferred; this remains a
     * fallback for a runtime that owns its own display.
     */
    fun input(action: String, argsJson: String): String? =
        if (!hooksReady) null else runCatching { nativeInput(action, argsJson) }.getOrNull()

    @JvmStatic
    private external fun nativeVersion(): String

    @JvmStatic
    private external fun nativeStart(apkPath: String, packageName: String): Boolean

    @JvmStatic
    private external fun nativeScreenshot(): ByteArray?

    @JvmStatic
    private external fun nativeInput(action: String, argsJson: String): String?
}

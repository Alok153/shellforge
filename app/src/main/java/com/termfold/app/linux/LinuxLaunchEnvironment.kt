package com.termfold.app.linux

import java.util.Locale

/**
 * Environment for a graphical Debian app.
 *
 * Android has no systemd-logind session, so GUI toolkits need a private runtime directory, X11
 * backends forced on, and a D-Bus address that outlives a single launch. Everything here is pure
 * data so the builder can be tested without a device.
 */
internal data class LinuxLaunchEnv(
    val values: Map<String, String>,
    val runtimeDir: String,
    val logPath: String,
)

internal object LinuxLaunchEnvironment {
    const val RUNTIME_DIR = "/tmp/runtime-root"
    const val LOG_DIR = "/root/.shellforge/logs/apps"
    const val ALSA_NULL_CONF = "/root/.shellforge/alsa-null.conf"
    const val DBUS_ADDRESS = "unix:path=$RUNTIME_DIR/bus"

    private val unsafe = Regex("[^A-Za-z0-9._+-]")

    fun logFileName(app: String): String {
        val base = app.substringAfterLast('/').trim().ifBlank { "app" }
        return unsafe.replace(base, "_").take(80) + ".log"
    }

    fun logPath(app: String): String = "$LOG_DIR/${logFileName(app)}"

    /** Required JVM flags so Java Swing/AWT apps paint on the bundled X11/Openbox desktop. */
    private val JAVA_SWING_FLAGS = listOf(
        "-Dsun.java2d.xrender=false",
        "-Djava.awt.headless=false",
        "-Djava.net.preferIPv4Stack=true",
    )

    /**
     * Auto-detect common Java Swing/AWT desktop apps (notably `/usr/bin/arduino`) so their
     * first launch works without the AWT splash blocking on X11. Users can still override the
     * per-app "Java / Swing mode" toggle.
     */
    fun autoJavaSwing(bin: String): Boolean {
        val path = bin.trim().lowercase(Locale.US)
        if (path == "/usr/bin/arduino" || path == "/usr/lib/arduino/arduino") return true
        val name = path.substringAfterLast('/')
        if (name in setOf("java", "javaw", "processing", "processing-java", "arduino", "arduino-ide")) return true
        return name in setOf(
            "eclipse", "netbeans", "idea", "idea.sh", "studio.sh", "android-studio",
            "bluej", "jedit", "freeplane", "jdownloader", "sqldeveloper", "spyder",
            "matlab",
        )
    }

    /** Preserve whatever the user already set while adding the flags exactly once. */
    fun javaToolOptions(existing: String?): String {
        val current = existing?.trim().orEmpty()
        val tokens = current.split(Regex("\\s+")).filter { it.isNotBlank() }
        val missing = JAVA_SWING_FLAGS.filterNot { it in tokens }
        return (listOf(current).filter { it.isNotEmpty() } + missing).joinToString(" ")
    }

    /**
     * Build the guest environment for one app. [pulseSocket] says whether a guest PulseAudio
     * socket already exists; otherwise apps get a silent ALSA null device and SDL's dummy driver
     * so they cannot hang or crash probing audio hardware Android does not expose.
     */
    fun graphical(
        display: String,
        auth: String,
        dpi: Int,
        app: String,
        software: Boolean = false,
        pulseSocket: Boolean = false,
        javaToolOptions: String? = null,
        javaSwing: Boolean = false,
    ): LinuxLaunchEnv {
        val scale = String.format(Locale.ROOT, "%.2f", dpi / 96.0)
        val log = logPath(app)
        val values = linkedMapOf(
            "DISPLAY" to ":$display",
            // PRoot/Android has no usable host Mesa driver: software Mesa is required either for
            // VirGL's virpipe transport or for the llvmpipe fallback.
            "LIBGL_ALWAYS_SOFTWARE" to "1",
            "XAUTHORITY" to auth,
            "XDG_SESSION_TYPE" to "x11",
            "XDG_RUNTIME_DIR" to RUNTIME_DIR,
            "DBUS_SESSION_BUS_ADDRESS" to DBUS_ADDRESS,
            "GDK_BACKEND" to "x11",
            "QT_QPA_PLATFORM" to "xcb",
            "QT_X11_NO_MITSHM" to "1",
            "QT_FONT_DPI" to dpi.toString(),
            "GDK_DPI_SCALE" to scale,
            "WINIT_X11_SCALE_FACTOR" to scale,
            "MOZ_ENABLE_WAYLAND" to "0",
            "NO_AT_BRIDGE" to "1",
            "LIBGL_DRI3_DISABLE" to "1",
            "XLIB_SKIP_ARGB_VISUALS" to "1",
            "AUDACITY_MODULES_PATH" to "",
            "_JAVA_AWT_WM_NONREPARENTING" to "1",
            "JAVA_TOOL_OPTIONS" to javaToolOptions(javaToolOptions),
            "SHELLFORGE_JAVA_SWING" to if (javaSwing) "1" else "0",
            "SHELLFORGE_APP_LOG" to log,
        )
        if (software) {
            // Bypass VirGL and use Mesa's CPU rasterizer so a broken virtio-gpu still paints.
            values["LIBGL_ALWAYS_SOFTWARE"] = "1"
            values["GALLIUM_DRIVER"] = "llvmpipe"
            values["MESA_LOADER_DRIVER_OVERRIDE"] = "llvmpipe"
            values["GDK_DISABLE"] = "gl,vulkan"
            values["GDK_GL"] = "disable"
            values["GSK_RENDERER"] = "cairo"
            values["GDK_BACKEND"] = "x11"
            values["QT_X11_NO_MITSHM"] = "1"
            values["NO_AT_BRIDGE"] = "1"
            values["LIBGL_DRI3_DISABLE"] = "1"
            values["XLIB_SKIP_ARGB_VISUALS"] = "1"
        }
        if (pulseSocket) {
            values["PULSE_SERVER"] = "unix:$RUNTIME_DIR/pulse/native"
            values["PIPEWIRE_RUNTIME_DIR"] = RUNTIME_DIR
            values["SDL_AUDIODRIVER"] = "pulseaudio"
        } else {
            values["ALSA_CONFIG_PATH"] = ALSA_NULL_CONF
            values["SDL_AUDIODRIVER"] = "dummy"
            values["PULSE_SERVER"] = "none"
        }
        return LinuxLaunchEnv(values, RUNTIME_DIR, log)
    }

    /** Guest-path counterpart of a log path for the host-side log viewer. */
    fun hostLog(rootfs: java.io.File, app: String): java.io.File =
        java.io.File(rootfs, logPath(app).trimStart('/'))
}

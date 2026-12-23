package com.termfold.app.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxLaunchEnvironmentTest {
    @Test
    fun `graphical environment forces x11 and safe audio fallback`() {
        val env = LinuxLaunchEnvironment.graphical(
            display = "42",
            auth = "/root/tf-42/auth",
            dpi = 144,
            app = "/usr/bin/firefox-esr",
        ).values
        assertEquals(":42", env["DISPLAY"])
        assertEquals("/root/tf-42/auth", env["XAUTHORITY"])
        assertEquals("/tmp/runtime-root", env["XDG_RUNTIME_DIR"])
        // dpi 144 / 96 = 1.50
        assertEquals("1.50", env["GDK_DPI_SCALE"])
        assertEquals("1.50", env["WINIT_X11_SCALE_FACTOR"])
        assertEquals("144", env["QT_FONT_DPI"])
        assertEquals("x11", env["XDG_SESSION_TYPE"])
        assertEquals("x11", env["GDK_BACKEND"])
        assertEquals("xcb", env["QT_QPA_PLATFORM"])
        assertEquals("1", env["QT_X11_NO_MITSHM"])
        assertEquals("0", env["MOZ_ENABLE_WAYLAND"])
        assertEquals("1", env["NO_AT_BRIDGE"])
        assertEquals("1", env["LIBGL_DRI3_DISABLE"])
        assertEquals("1", env["XLIB_SKIP_ARGB_VISUALS"])
        assertEquals("", env["AUDACITY_MODULES_PATH"])
        assertEquals("unix:path=/tmp/runtime-root/bus", env["DBUS_SESSION_BUS_ADDRESS"])
        assertEquals("dummy", env["SDL_AUDIODRIVER"])
        assertEquals("/root/.shellforge/alsa-null.conf", env["ALSA_CONFIG_PATH"])
        assertEquals("none", env["PULSE_SERVER"])
        assertEquals("1", env["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("/root/.shellforge/logs/apps/firefox-esr.log", env["SHELLFORGE_APP_LOG"])
        assertEquals("1", env["_JAVA_AWT_WM_NONREPARENTING"])
        assertEquals(
            "-Dsun.java2d.xrender=false -Djava.awt.headless=false -Djava.net.preferIPv4Stack=true",
            env["JAVA_TOOL_OPTIONS"],
        )
        assertEquals("0", env["SHELLFORGE_JAVA_SWING"])
        assertFalse(env.containsKey("GALLIUM_DRIVER"))
        assertFalse(env.containsKey("MESA_LOADER_DRIVER_OVERRIDE"))
        assertFalse(env.containsKey("GDK_DISABLE"))
        assertFalse(env.containsKey("GDK_GL"))
        assertFalse(env.containsKey("GSK_RENDERER"))
    }

    @Test
    fun `software rendering bypasses virgl and llvmpipe is explicit`() {
        val env = LinuxLaunchEnvironment.graphical(
            display = "7",
            auth = "/root/tf-7/auth",
            dpi = 96,
            app = "gimp",
            software = true,
        ).values
        assertEquals("1", env["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("llvmpipe", env["GALLIUM_DRIVER"])
        assertEquals("llvmpipe", env["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("1.00", env["GDK_DPI_SCALE"])
        assertEquals("gl,vulkan", env["GDK_DISABLE"])
        assertEquals("disable", env["GDK_GL"])
        assertEquals("cairo", env["GSK_RENDERER"])
        assertEquals("x11", env["GDK_BACKEND"])
        assertEquals("1", env["QT_X11_NO_MITSHM"])
        assertEquals("1", env["NO_AT_BRIDGE"])
        assertEquals("1", env["LIBGL_DRI3_DISABLE"])
        assertEquals("1", env["XLIB_SKIP_ARGB_VISUALS"])
    }

    @Test
    fun `existing java tool options are preserved and flags are not duplicated`() {
        val once = LinuxLaunchEnvironment.javaToolOptions("-Xmx2g -Dfoo=bar")
        assertEquals(
            "-Xmx2g -Dfoo=bar -Dsun.java2d.xrender=false -Djava.awt.headless=false -Djava.net.preferIPv4Stack=true",
            once,
        )
        val twice = LinuxLaunchEnvironment.javaToolOptions(once)
        assertEquals(once, twice)
        val env = LinuxLaunchEnvironment.graphical(
            display = "7",
            auth = "/root/tf-7/auth",
            dpi = 96,
            app = "arduino",
            javaToolOptions = twice,
        ).values
        assertEquals(once, env["JAVA_TOOL_OPTIONS"])
        assertEquals("1", env["_JAVA_AWT_WM_NONREPARENTING"])
    }

    @Test
    fun `software off keeps virpipe software mesa but toolkit workarounds gated`() {
        val gpuEnv = LinuxLaunchEnvironment.graphical(
            display = "11",
            auth = "/root/tf-11/auth",
            dpi = 96,
            app = "/usr/bin/arduino",
            software = false,
            javaSwing = true,
        ).values
        assertEquals("1", gpuEnv["LIBGL_ALWAYS_SOFTWARE"])
        assertFalse(gpuEnv.containsKey("GALLIUM_DRIVER"))
        assertFalse(gpuEnv.containsKey("GDK_DISABLE"))
        assertFalse(gpuEnv.containsKey("GDK_GL"))
        assertFalse(gpuEnv.containsKey("GSK_RENDERER"))
        assertFalse(gpuEnv.containsKey("MESA_LOADER_DRIVER_OVERRIDE"))
        assertEquals("1", gpuEnv["_JAVA_AWT_WM_NONREPARENTING"])
        assertEquals("1", gpuEnv["SHELLFORGE_JAVA_SWING"])
        assertTrue(gpuEnv["JAVA_TOOL_OPTIONS"]!!.contains("-Djava.net.preferIPv4Stack=true"))
        assertTrue(gpuEnv["JAVA_TOOL_OPTIONS"]!!.contains("-Dsun.java2d.xrender=false"))
        assertTrue(gpuEnv["JAVA_TOOL_OPTIONS"]!!.contains("-Djava.awt.headless=false"))
        val merged = LinuxLaunchEnvironment.javaToolOptions("-Djava.net.preferIPv4Stack=true -Xmx1g")
        assertEquals(1, Regex("-Djava.net.preferIPv4Stack=true").findAll(merged).count())
    }

    @Test
    fun `auto detects arduino and java desktop apps without flagging native apps`() {
        assertTrue(LinuxLaunchEnvironment.autoJavaSwing("/usr/bin/arduino"))
        assertTrue(LinuxLaunchEnvironment.autoJavaSwing("arduino"))
        assertTrue(LinuxLaunchEnvironment.autoJavaSwing("/usr/bin/java"))
        assertTrue(LinuxLaunchEnvironment.autoJavaSwing("/usr/bin/eclipse"))
        assertTrue(LinuxLaunchEnvironment.autoJavaSwing("/usr/bin/processing"))
        assertFalse(LinuxLaunchEnvironment.autoJavaSwing("/usr/bin/firefox-esr"))
        assertFalse(LinuxLaunchEnvironment.autoJavaSwing("/usr/bin/gimp"))
        assertFalse(LinuxLaunchEnvironment.autoJavaSwing("/usr/bin/inkscape"))
    }

    @Test
    fun `wrapper paths map to a stable app log name`() {
        assertEquals("/root/.shellforge/logs/apps/arduino.log", LinuxLaunchEnvironment.logPath("/usr/bin/arduino"))
    }

    @Test
    fun `pulse socket uses real audio when available`() {
        val env = LinuxLaunchEnvironment.graphical(
            display = "3",
            auth = "/root/tf-3/auth",
            dpi = 96,
            app = "vlc",
            pulseSocket = true,
        ).values
        assertEquals("unix:/tmp/runtime-root/pulse/native", env["PULSE_SERVER"])
        assertEquals("/tmp/runtime-root", env["PIPEWIRE_RUNTIME_DIR"])
        assertEquals("pulseaudio", env["SDL_AUDIODRIVER"])
        assertEquals("", env["AUDACITY_MODULES_PATH"])
        assertFalse(env.containsKey("ALSA_CONFIG_PATH"))
    }

    @Test
    fun `log names are sanitized and stable`() {
        assertEquals("libreoffice.log", LinuxLaunchEnvironment.logFileName("libreoffice"))
        assertEquals("my_app.log", LinuxLaunchEnvironment.logFileName("/opt/my app"))
        assertEquals("app.log", LinuxLaunchEnvironment.logFileName(""))
        assertEquals("AppRun.log", LinuxLaunchEnvironment.logFileName("/opt/termfold-images/x/AppRun"))
        assertTrue(LinuxLaunchEnvironment.logPath("htop").startsWith("/root/.shellforge/logs/apps/"))
    }
}

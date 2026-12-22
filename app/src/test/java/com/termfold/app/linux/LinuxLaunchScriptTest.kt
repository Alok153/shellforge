package com.termfold.app.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LinuxLaunchScriptTest {
    private fun prelude() = File("src/main/assets/${LinuxLaunchScript.PRELUDE_ASSET}").readText()
    private fun display() = File("src/main/assets/${LinuxLaunchScript.SCRIPT_ASSET}").readText()
    private fun assembled() = LinuxLaunchScript.assemble(prelude(), display())

    @Test
    fun `assemble keeps shebang first and injects prelude before body`() {
        val out = LinuxLaunchScript.assemble("# helper\nhelper() { :; }\n", "#!/bin/bash\r\necho hi\r\n")
        assertTrue(out.startsWith("#!/bin/bash\n"))
        val helperAt = out.indexOf("# helper")
        val bodyAt = out.indexOf("echo hi")
        assertTrue(helperAt > 0)
        assertTrue(bodyAt > helperAt)
        assertTrue(out.endsWith("echo hi\n"))
        assertTrue(!out.contains("\r"))
        assertEquals(1, out.lines().count { it == "#!/bin/bash" })
    }

    @Test
    fun `assembled launcher carries x11 gtk and wxwidgets fixes`() {
        val script = assembled()
        assertEquals(LinuxLaunchScript.ALSA_NULL_CONF, LinuxLaunchEnvironment.ALSA_NULL_CONF)
        listOf(
            "XLIB_SKIP_ARGB_VISUALS=1",
            "NO_AT_BRIDGE=1",
            "LIBGL_DRI3_DISABLE=1",
            "QT_X11_NO_MITSHM=1",
            "GDK_DISABLE=gl,vulkan",
            "GDK_GL=disable",
            "GSK_RENDERER=cairo",
            "GDK_BACKEND=x11",
            "_JAVA_AWT_WM_NONREPARENTING=1",
            "JAVA_TOOL_OPTIONS",
            "-Dsun.java2d.xrender=false",
            "-Djava.awt.headless=false",
            "-extension MIT-SHM",
            "Xtigervnc -help",
            "MIT-SHM",
        ).forEach { token -> assertTrue("missing $token", script.contains(token)) }
    }

    @Test
    fun `assembled launcher generates alsa null config and stale audacity cleanup`() {
        val script = assembled()
        listOf(
            ".shellforge/alsa-null.conf",
            "pcm.!default { type null }",
            "ctl.!default { type null }",
            "ALSA_CONFIG_PATH",
            "SDL_AUDIODRIVER=dummy",
            "AUDACITY_MODULES_PATH",
            "PULSE_SERVER=none",
            "AUDACITY_MODULES_PATH=\"\"",
            "audacity|audacity*",
            "pidof audacity",
            "pgrep -x audacity",
            "/tmp/audacity-*",
            "rm -rf -- \"\$lock\"",
        ).forEach { token -> assertTrue("missing $token", script.contains(token)) }
    }

    @Test
    fun `assembled launcher logs unbuffered app openbox x11 and final exit`() {
        val script = assembled()
        listOf(
            "stdbuf -o0 -e0",
            "APP_LOG",
            ">>\"\$APP_LOG\" 2>&1",
            "shellforge_prepare_java",
            "shellforge_start_vnc",
            "shellforge_start_openbox",
            "shellforge_launch_app",
            "DISPLAY=",
            "LIBGL_ALWAYS_SOFTWARE",
            "ALSA_CONFIG_PATH",
            "DBUS_SESSION_BUS_ADDRESS",
            "shellforge_log_header",
            "shellforge_log_exit",
            "exit_code=%s",
            "signal=%s",
            "trap cleanup EXIT",
            "trap 'exit 130' INT",
            "openbox --sm-disable --config-file",
        ).forEach { token -> assertTrue("missing $token", script.contains(token)) }
        // Openbox and Xtigervnc must not be silenced to /dev/null any more.
        assertTrue(!script.contains("openbox --sm-disable --config-file \"\$dir/window.xml\" >/dev/null"))
        // Software rendering vars are only selected by the software=1 guard, never by the
        // no-GPU fallback label alone.
        assertTrue(script.contains("if [ \"\${software:-0}\" = 1 ]; then"))
        assertTrue(
            !script.contains("if [ \"\$accel\" = software ]; then\n  shellforge_enable_software_gl"),
        )
    }

    @Test
    fun `prelude keeps alsa null body in sync with builder constant`() {
        assertTrue(prelude().replace("\r\n", "\n").contains(LinuxLaunchScript.ALSA_NULL_BODY.trim()))
    }
}

package com.termfold.app.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxLaunchLogTest {
    @Test
    fun `parses every status line the display wrapper writes`() {
        assertEquals(
            LaunchStatus(LaunchStatus.Kind.WINDOW_MAPPED, elapsedMs = 450),
            LinuxLaunchLog.parseStatus("window-mapped 450\n"),
        )
        assertEquals(
            LaunchStatus(LaunchStatus.Kind.NO_WINDOW, elapsedMs = 10000),
            LinuxLaunchLog.parseStatus("no-window 10000"),
        )
        assertEquals(
            LaunchStatus(LaunchStatus.Kind.CLIENT_EXIT, exitCode = 127, elapsedMs = 820),
            LinuxLaunchLog.parseStatus("client-exit 127 820"),
        )
        assertEquals(
            LaunchStatus(LaunchStatus.Kind.CLIENT_EXIT, exitCode = 0, elapsedMs = 50),
            LinuxLaunchLog.parseStatus("client-exit 0 50"),
        )
        assertEquals(null, LinuxLaunchLog.parseStatus("garbage"))
    }

    @Test
    fun `last status wins and early failures are classified`() {
        val noWindow = LinuxLaunchLog.parseStatus("window-mapped 20\nno-window 10000")
        assertEquals(LaunchStatus.Kind.NO_WINDOW, noWindow?.kind)
        assertTrue(LinuxLaunchLog.isEarlyFailure(noWindow))

        val crash = LinuxLaunchLog.parseStatus("client-exit 134 1200")
        assertTrue(LinuxLaunchLog.isEarlyFailure(crash))

        val clean = LinuxLaunchLog.parseStatus("client-exit 0 1200")
        assertFalse(LinuxLaunchLog.isEarlyFailure(clean))

        val lateCrash = LinuxLaunchLog.parseStatus("client-exit 1 25000")
        assertFalse(LinuxLaunchLog.isEarlyFailure(lateCrash))

        val mapped = LinuxLaunchLog.parseStatus("window-mapped 600")
        assertFalse(LinuxLaunchLog.isEarlyFailure(mapped))
    }

    @Test
    fun `graphics errors suggest software rendering`() {
        assertTrue(LinuxLaunchLog.suggestsSoftwareRendering("MESA-LOADER: failed to open virgl"))
        assertTrue(LinuxLaunchLog.suggestsSoftwareRendering("libGL error: MESA-LOADER: failed to open swrast"))
        assertTrue(LinuxLaunchLog.suggestsSoftwareRendering("GLX: BadValue (integer parameter out of range)"))
        assertFalse(LinuxLaunchLog.suggestsSoftwareRendering("Could not find module 'gtk'"))
    }

    @Test
    fun `log cleanup strips ansi secrets and long lines`() {
        val log = "\u001B[31mError: token=abc123\u001B[0m\n" +
            "Authorization: Bearer supersecret\n" +
            "normal line " + "x".repeat(400)
        val tail = LinuxLaunchLog.tail(log, lines = 3, width = 120)
        assertFalse(tail.contains("\u001B"))
        assertFalse(tail.contains("abc123"))
        assertFalse(tail.contains("supersecret"))
        assertTrue(tail.lines().all { it.length <= 120 })
        assertTrue(tail.contains("normal line"))
    }

    @Test
    fun `thread dump uses kill QUIT on the child java PID and quotes app path`() {
        val command = LinuxThreadDump.command("/usr/bin/arduino")
        assertTrue(command.contains("kill -QUIT"))
        assertTrue(command.contains("/proc/[0-9]*/comm"))
        assertTrue(command.contains("= \"java\""))
        assertTrue(command.contains("app_bin='/usr/bin/arduino'"))
        assertTrue(command.contains("app_name='arduino'"))
        assertTrue(command.contains("No child java process found"))
        // Single quotes in app names cannot break out of the generated shell command.
        val quoted = LinuxThreadDump.shellQuote("a'b")
        assertEquals("'a'\\''b'", quoted)
    }

    @Test
    fun `failure description includes exit code and graphics hint`() {
        val status = LaunchStatus(LaunchStatus.Kind.CLIENT_EXIT, exitCode = 139, elapsedMs = 700)
        val text = LinuxLaunchLog.describe("gimp", "libGL error: virgl failed\nsegmentation fault", status)
        assertTrue(text.contains("gimp did not open a window"))
        assertTrue(text.contains("Exit code: 139"))
        assertTrue(text.contains("virgl failed"))
        assertTrue(text.contains("Retry with software rendering"))
    }
}

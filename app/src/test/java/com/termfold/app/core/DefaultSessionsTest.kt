package com.termfold.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultSessionsTest {

    @Test
    fun `fresh install presets match the free agent list`() {
        val presets = DefaultSessions.initial()
        assertEquals(
            listOf("Shell", "OpenCode", "Free-Pi", "Antigravity", "Copilot CLI", "Pi"),
            presets.map { it.name },
        )
        assertEquals(
            listOf(true, true, true, false, false, false),
            presets.map { it.enabled },
        )
        assertEquals("opencode", presets.first { it.name == "OpenCode" }.command)
        assertEquals("free-pi-cli", presets.first { it.name == "Free-Pi" }.command)
        assertEquals("agy", presets.first { it.name == "Antigravity" }.command)
        assertEquals("copilot", presets.first { it.name == "Copilot CLI" }.command)
        assertEquals("pi", presets.first { it.name == "Pi" }.command)
    }

    @Test
    fun `new projects only receive enabled templates`() {
        val sessions = DefaultSessions.forNewProject(DefaultSessions.initial())
        assertEquals(listOf("Shell", "OpenCode", "Free-Pi"), sessions.map { it.name })
        // Shell has no command; the agent entries keep their one-time install command.
        assertEquals("", sessions[0].command)
        assertEquals("npm install -g free-pi-cli@latest", sessions[2].installCommand)
    }

    @Test
    fun `a disabled template is not copied`() {
        val defaults = DefaultSessions.initial().map {
            if (it.name == "OpenCode") it.copy(enabled = false) else it
        }
        assertEquals(
            listOf("Shell", "Free-Pi"),
            DefaultSessions.forNewProject(defaults).map { it.name },
        )
    }

    @Test
    fun `apply skips sessions with the same label or command`() {
        val folder = Folder(
            id = "p1",
            name = "demo",
            path = "/root/projects/demo",
            tint = 0,
            sessions = listOf(
                Session("a", "Shell", "", 0),
                Session("b", "My agent", "opencode", 1),
                Session("c", "Free-Pi", "free-pi-cli", 2),
            ),
        )
        val defaults = DefaultSessions.initial()
        val missing = DefaultSessions.missingIn(folder, defaults)
        // Shell by label, OpenCode by command and Free-Pi by label are all covered. The disabled
        // presets are never considered.
        assertTrue(missing.isEmpty())
    }

    @Test
    fun `apply deduplicates ACP sessions by agent id`() {
        val folder = Folder(
            id = "p1",
            name = "demo",
            path = "/root/projects/demo",
            tint = 0,
            sessions = listOf(Session("a", "Chat", "", 0, acpAgentId = "opencode")),
        )
        val defaults = DefaultSessions.initial()
        val missing = DefaultSessions.missingIn(folder, defaults)
        assertFalse(missing.any { it.name == "OpenCode" })
    }

    @Test
    fun `applying twice never duplicates a session`() {
        val defaults = DefaultSessions.initial()
        val folder = Folder("p1", "demo", "/root/projects/demo", 0)
        val once = DefaultSessions.addMissing(folder, defaults)
        val twice = DefaultSessions.addMissing(once, defaults)
        assertEquals(3, once.sessions.size)
        assertEquals(once.sessions.map { it.id }, twice.sessions.map { it.id })
    }

    @Test
    fun `restoring presets keeps edits and brings back deleted entries`() {
        val edited = DefaultSessions.initial()
            .filterNot { it.name == "Pi" }
            .map { if (it.name == "OpenCode") it.copy(name = "OpenCode (work)") else it }
        val restored = DefaultSessions.restoreMissing(edited)
        assertTrue(restored.any { it.name == "OpenCode (work)" })
        assertTrue(restored.any { it.name == "Pi" })
        assertEquals(6, restored.size)
    }

    @Test
    fun `shell is restored if the stored list lost it`() {
        val restored = DefaultSessions.ensureBase(
            listOf(DefaultSession("x", "Mine", "mine", builtIn = false)),
        )
        assertEquals("Shell", restored.first().name)
        assertEquals(DefaultSessions.PRESET_SHELL, restored.first().presetKey)
    }

    @Test
    fun `an ACP template becomes an agent session with no shell command`() {
        val session = DefaultSessions.toSession(
            DefaultSession(
                id = "x",
                name = "Chat",
                command = "opencode",
                kind = SessionKind.ACP,
                installCommand = "ignored",
            ),
            tint = 0,
        )
        assertEquals("", session.command)
        assertEquals("opencode", session.acpAgentId)
        assertEquals("", session.installCommand)
    }
}

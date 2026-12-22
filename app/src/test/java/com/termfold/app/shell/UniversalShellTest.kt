package com.termfold.app.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalShellTest {
    @Test
    fun `universal shell folder has blank path so sessions start at guest home`() {
        val folder = UniversalShell.folder(UniversalShell.sessions.value)
        assertEquals(UniversalShell.ID, folder.id)
        assertEquals(UniversalShell.TITLE, folder.name)
        assertTrue(folder.path.isEmpty())

        val spec = UniversalShell.spec()
        assertNotNull(spec)
        // TerminalScreen turns a blank folder path into a null workspace; ShellSessions then
        // falls back to ShellConfig.GUEST_HOME (`~`), independent of any project.
        val workspace = folder.path.takeIf { it.isNotBlank() }
        assertNull(workspace)
        assertNull(spec!!.workspace)
        assertEquals("", spec.initialCommand)
        assertEquals(UniversalShell.TITLE, spec.title)
    }

    @Test
    fun `universal shell keys route outside project namespace`() {
        assertEquals("universal-shell/home", UniversalShell.key())
        assertEquals("universal-shell/extra", UniversalShell.key("extra"))
        assertEquals(
            TerminalHost.sessionKey(UniversalShell.ID, UniversalShell.PRIMARY),
            UniversalShell.key(UniversalShell.PRIMARY),
        )
        assertNotEquals(TerminalHost.sessionKey("some-project", UniversalShell.PRIMARY), UniversalShell.key())
        assertEquals(UniversalShell.key(), UniversalShell.key(UniversalShell.PRIMARY))
    }

    @Test
    fun `primary shell persists while extra shells add and remove`() {
        val originalIds = UniversalShell.sessions.value.map { it.id }
        val added = mutableListOf<String>()
        try {
            val first = UniversalShell.add().also { added += it }
            val second = UniversalShell.add().also { added += it }
            assertNotEquals(first, second)
            assertNotEquals(UniversalShell.PRIMARY, first)

            val sessions = UniversalShell.sessions.value
            assertTrue(sessions.any { it.id == UniversalShell.PRIMARY && it.name == UniversalShell.TITLE })
            assertTrue(sessions.any { it.id == first && it.name == "Shell 2" })
            assertTrue(sessions.any { it.id == second && it.name == "Shell 3" })
            // Extra shells also stay home-rooted.
            assertNull(UniversalShell.spec(first)!!.workspace)
            assertNull(UniversalShell.spec(second)!!.workspace)
            // Every session gets its own TerminalHost key.
            assertEquals(3, sessions.map { UniversalShell.key(it.id) }.toSet().size)

            // Removing the primary id is ignored so `~` always remains.
            UniversalShell.remove(UniversalShell.PRIMARY)
            assertTrue(UniversalShell.sessions.value.any { it.id == UniversalShell.PRIMARY })

            UniversalShell.remove(first)
            assertTrue(UniversalShell.sessions.value.none { it.id == first })
            assertTrue(UniversalShell.sessions.value.any { it.id == UniversalShell.PRIMARY })
        } finally {
            added.forEach(UniversalShell::remove)
        }
        assertEquals(originalIds, UniversalShell.sessions.value.map { it.id })
    }
}

package com.termfold.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManagerTest {

    @Test
    fun `a higher version is newer`() {
        assertTrue(UpdateManager.isNewer("2.2.2", "2.2.1"))
        assertTrue(UpdateManager.isNewer("2.10.0", "2.9.9"))
        assertTrue(UpdateManager.isNewer("v3.0", "2.9.9"))
        assertTrue(UpdateManager.isNewer("2.2.1.1", "2.2.1"))
    }

    @Test
    fun `the same or a lower version is not newer`() {
        assertFalse(UpdateManager.isNewer("2.2.1", "2.2.1"))
        assertFalse(UpdateManager.isNewer("2.2", "2.2.0"))
        assertFalse(UpdateManager.isNewer("2.1.9", "2.2.0"))
    }

    @Test
    fun `updates come from the Alok153 shellforge repository`() {
        assertEquals("Alok153/shellforge", UpdateManager.REPO)
    }

    @Test
    fun `github token prefers GITHUB_TOKEN and accepts GH_TOKEN fallback`() {
        assertEquals("ghp_primary", UpdateManager.githubToken(mapOf("GITHUB_TOKEN" to " ghp_primary ")))
        assertEquals(
            "ghp_fallback",
            UpdateManager.githubToken(mapOf("GH_TOKEN" to "ghp_fallback")),
        )
        assertEquals(
            "ghp_primary",
            UpdateManager.githubToken(mapOf("GITHUB_TOKEN" to "ghp_primary", "GH_TOKEN" to "ghp_fallback")),
        )
        assertNull(UpdateManager.githubToken(mapOf("GITHUB_TOKEN" to "  ", "GH_TOKEN" to "")))
        assertNull(UpdateManager.githubToken(emptyMap()))
    }

    @Test
    fun `missing release message names the repository and explains the token fallback`() {
        assertEquals(
            "No release found at github.com/Alok153/shellforge (publish a GitHub release, " +
                "or add GITHUB_TOKEN in API Keys if the repo is private).",
            UpdateManager.NOT_FOUND_MESSAGE,
        )
    }
}

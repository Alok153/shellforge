package com.termfold.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EnvVaultTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun rootfs(): File = temp.newFolder("rootfs").also {
        File(it, "root").mkdirs()
        File(it, "etc/profile.d").mkdirs()
    }

    @Test
    fun `values with quotes and spaces survive a save and load`() {
        val rootfs = rootfs()
        EnvVault.save(
            rootfs,
            mapOf(
                "OPENROUTER_API_KEY" to "sk-or-v1-abc123",
                "GITHUB_TOKEN" to "it's a token with 'quotes' and spaces",
                "CUSTOM_KEY" to "kept",
            ),
        )

        val loaded = EnvVault.load(rootfs)

        assertEquals("sk-or-v1-abc123", loaded["OPENROUTER_API_KEY"])
        assertEquals("it's a token with 'quotes' and spaces", loaded["GITHUB_TOKEN"])
        assertEquals("kept", loaded["CUSTOM_KEY"])
    }

    @Test
    fun `blank values remove the key`() {
        val rootfs = rootfs()
        EnvVault.save(rootfs, mapOf("GROQ_API_KEY" to "gsk_123", "GEMINI_API_KEY" to "gem"))
        EnvVault.save(rootfs, mapOf("GROQ_API_KEY" to "gsk_123", "GEMINI_API_KEY" to ""))

        val loaded = EnvVault.load(rootfs)
        assertEquals("gsk_123", loaded["GROQ_API_KEY"])
        assertTrue("GEMINI_API_KEY" !in loaded)
    }

    @Test
    fun `hook is added once and keeps existing bashrc content`() {
        val rootfs = rootfs()
        val bashrc = File(rootfs, "root/.bashrc")
        bashrc.writeText("export PATH=\$PATH:/opt/bin\n")

        EnvVault.ensureHook(rootfs)
        EnvVault.ensureHook(rootfs)

        val text = bashrc.readText()
        assertTrue(text.contains("export PATH=\$PATH:/opt/bin"))
        assertEquals(1, Regex("ShellForge env vault:start").findAll(text).count())
        assertEquals(1, Regex("ShellForge env vault:end").findAll(text).count())
        assertTrue(text.contains("\$HOME/.shellforge/env.sh"))
        assertTrue(File(rootfs, "etc/profile.d/00-shellforge-env.sh").isFile)
    }

    @Test
    fun `missing file reads as an empty vault`() {
        assertTrue(EnvVault.load(rootfs()).isEmpty())
    }

    @Test
    fun `NVIDIA key is offered beside the existing providers`() {
        val entry = EnvVault.known.firstOrNull { it.key == "NVIDIA_API_KEY" }
        assertTrue(entry != null)
        assertEquals("nvapi-…", entry?.placeholder)
        assertTrue(entry?.hint.orEmpty().contains("integrate.api.nvidia.com"))

        val rootfs = rootfs()
        EnvVault.save(rootfs, mapOf("NVIDIA_API_KEY" to "nvapi-test-key"))
        assertEquals("nvapi-test-key", EnvVault.load(rootfs)["NVIDIA_API_KEY"])
    }
}

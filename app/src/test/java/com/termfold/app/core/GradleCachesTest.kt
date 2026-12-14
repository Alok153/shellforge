package com.termfold.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GradleCachesTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun rootfs(): File = temp.newFolder("rootfs")

    @Test
    fun `adds build caching without touching existing properties`() {
        val rootfs = rootfs()
        val properties = File(rootfs, "root/.gradle/gradle.properties")
        properties.parentFile?.mkdirs()
        properties.writeText("org.gradle.jvmargs=-Xmx2g\n")

        GradleCaches.ensureProperties(rootfs)
        GradleCaches.ensureProperties(rootfs)

        val text = properties.readText()
        assertTrue(text.contains("org.gradle.jvmargs=-Xmx2g"))
        assertEquals(1, Regex("(?m)^org\\.gradle\\.caching=true$").findAll(text).count())
    }

    @Test
    fun `turns an existing false value on and keeps the rest`() {
        val rootfs = rootfs()
        val properties = File(rootfs, "root/.gradle/gradle.properties")
        properties.parentFile?.mkdirs()
        properties.writeText("org.gradle.caching = false\norg.gradle.parallel=true\n")

        GradleCaches.ensureProperties(rootfs)

        assertEquals(
            "org.gradle.caching=true\norg.gradle.parallel=true\n",
            properties.readText(),
        )
    }

    @Test
    fun `centralizing adds and removes only the managed bashrc block`() {
        val rootfs = rootfs()
        val bashrc = File(rootfs, "root/.bashrc")
        bashrc.parentFile?.mkdirs()
        bashrc.writeText("export EDITOR=vim\n")

        GradleCaches.setCentralized(rootfs, true)
        assertTrue(GradleCaches.isCentralized(rootfs))
        val script = File(rootfs, "root/.shellforge/gradle-cache.sh")
        assertTrue(script.isFile)
        val enabled = bashrc.readText()
        assertTrue(enabled.contains("export EDITOR=vim"))
        assertTrue(script.readText().contains("--project-cache-dir"))
        assertTrue(script.readText().contains("basename \"\$PWD\""))

        GradleCaches.setCentralized(rootfs, false)
        assertFalse(GradleCaches.isCentralized(rootfs))
        assertFalse(File(rootfs, "root/.shellforge/gradle-cache.sh").exists())
        assertEquals("export EDITOR=vim\n", bashrc.readText())
    }
}

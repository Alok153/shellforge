package com.termfold.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageBreakdownTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun file(dir: File, name: String, bytes: Int): File {
        val file = File(dir, name)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(bytes))
        return file
    }

    @Test
    fun `categories add up and projects list the largest first`() {
        val rootfs = temp.newFolder("rootfs")
        file(rootfs, "root/projects/Small/app.txt", 10)
        file(rootfs, "root/projects/Big/app.txt", 300)
        file(rootfs, "root/.gradle/caches/one.bin", 200)
        file(rootfs, "root/.npm/_cacache/two.bin", 100)
        file(rootfs, "opt/android-sdk/platform.bin", 50)
        file(rootfs, "opt/node/bin/node", 40)
        file(rootfs, "root/.config/agent/config", 30)
        file(rootfs, "tmp/scratch", 20)
        file(rootfs, "usr/lib/base.so", 5)

        val breakdown = StorageBreakdown.measure(rootfs, force = true)

        assertEquals(310L, breakdown.category(StorageBreakdown.PROJECTS)?.bytes)
        assertEquals(300L, breakdown.category(StorageBreakdown.CACHES)?.bytes)
        assertEquals(90L, breakdown.category(StorageBreakdown.SDK)?.bytes)
        assertEquals(30L, breakdown.category(StorageBreakdown.AGENTS)?.bytes)
        // Everything not in a named category: /tmp and the base system itself.
        assertEquals(25L, breakdown.category(StorageBreakdown.BASE)?.bytes)
        assertEquals(755L, breakdown.total)
        assertEquals(20L, breakdown.tempBytes)
        assertEquals(listOf("Big", "Small"), breakdown.projects.map { it.name })
    }

    @Test
    fun `clean clears only the chosen cache and reports the bytes freed`() {
        val rootfs = temp.newFolder("rootfs")
        file(rootfs, "root/.gradle/caches/one.bin", 200)
        file(rootfs, "root/.npm/_cacache/two.bin", 100)
        file(rootfs, "tmp/scratch", 20)
        File(rootfs, "root/projects/App").mkdirs()
        file(rootfs, "root/projects/App/main.kt", 10)

        file(rootfs, "root/.cache/gradle-projects/App/one.bin", 30)
        file(rootfs, "root/.cache/other/keep.bin", 40)

        val gradle = StorageBreakdown.clean(CacheKind.GRADLE, rootfs)
        assertEquals(230L, gradle)
        assertFalse(File(rootfs, "root/.gradle/caches").exists())
        assertFalse(File(rootfs, "root/.cache/gradle-projects").exists())
        assertTrue(File(rootfs, "root/.cache/other/keep.bin").isFile)
        assertTrue(File(rootfs, "root/.npm/_cacache/two.bin").isFile)

        val tempFreed = StorageBreakdown.clean(CacheKind.TEMP, rootfs)
        assertEquals(20L, tempFreed)
        assertTrue(File(rootfs, "tmp").isDirectory)
        assertTrue(File(rootfs, "tmp").listFiles().isNullOrEmpty())
        assertTrue(File(rootfs, "root/projects/App/main.kt").isFile)
    }
}

package com.termfold.app.androidtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UiSnapshotsTest {

    private fun project(): File =
        Files.createTempDirectory("ui-snapshots").toFile().apply { mkdirs() }

    private fun png(file: File, bytes: Int = 8): File {
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(bytes) { 1 })
        return file
    }

    @Test
    fun `finds roborazzi renders newest first`() {
        val root = project()
        try {
            val dir = File(root, "app/build/outputs/roborazzi")
            val old = png(File(dir, "com.example.MainTest.old.png"))
            val fresh = png(File(dir, "com.example.MainTest.fresh.png"))
            old.setLastModified(1_000_000)
            fresh.setLastModified(2_000_000)

            val shots = UiSnapshots.scanProject(root)

            assertEquals(2, shots.size)
            assertEquals("com.example.MainTest.fresh", shots[0].testName)
            assertEquals("com.example.MainTest.old", shots[1].testName)
            assertEquals(root.name, shots[0].project)
            assertTrue(shots[0].size > 0)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `includes custom screenshot outputs but not unrelated build art`() {
        val root = project()
        try {
            png(File(root, "app/build/outputs/screenshots/login.png"))
            png(File(root, "app/build/outputs/apk/debug/icon.png"))
            png(File(root, "app/build/generated/res/icon.png"))

            val shots = UiSnapshots.scanProject(root)

            assertEquals(1, shots.size)
            assertEquals("login", shots[0].testName)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `empty or missing folders yield no screenshots`() {
        val root = project()
        try {
            assertEquals(0, UiSnapshots.scanProject(root).size)
            assertEquals(0, UiSnapshots.scanProject(File(root, "missing")).size)
        } finally {
            root.deleteRecursively()
        }
    }
}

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

    @Test
    fun `adds aapt2 override only when native aapt2 is executable and preserves user lines`() {
        val rootfs = rootfs()
        val properties = File(rootfs, "root/.gradle/gradle.properties")
        properties.parentFile?.mkdirs()
        properties.writeText("org.gradle.jvmargs=-Xmx2g\n")

        // No /usr/bin/aapt2 yet: only the build cache property is added.
        GradleCaches.ensureProperties(rootfs)
        assertFalse(properties.readText().contains("aapt2FromMavenOverride"))

        // Present but not executable: still must not configure the override.
        val aapt2 = File(rootfs, "usr/bin/aapt2")
        aapt2.parentFile?.mkdirs()
        aapt2.writeText("#!/bin/sh\n")
        aapt2.setExecutable(false, false)
        GradleCaches.ensureProperties(rootfs)
        assertFalse(properties.readText().contains("aapt2FromMavenOverride"))

        // Executable native aapt2: add once, keep user properties, stay idempotent.
        aapt2.setExecutable(true, false)
        GradleCaches.ensureProperties(rootfs)
        GradleCaches.ensureProperties(rootfs)
        val text = properties.readText()
        assertTrue(text.contains("org.gradle.jvmargs=-Xmx2g"))
        assertTrue(text.contains("org.gradle.caching=true"))
        assertEquals(
            1,
            Regex("(?m)^android\\.aapt2FromMavenOverride=/usr/bin/aapt2$").findAll(text).count(),
        )
    }

    @Test
    fun `normalizes existing aapt2 override without duplicates or losing user properties`() {
        val rootfs = rootfs()
        val aapt2 = File(rootfs, "usr/bin/aapt2")
        aapt2.parentFile?.mkdirs()
        aapt2.writeText("#!/bin/sh\n")
        aapt2.setExecutable(true, false)
        val properties = File(rootfs, "root/.gradle/gradle.properties")
        properties.parentFile?.mkdirs()
        properties.writeText(
            "org.gradle.jvmargs=-Xmx2g\n" +
                "android.aapt2FromMavenOverride=/opt/android-sdk/aapt2\n" +
                "org.gradle.parallel=true\n" +
                "android.aapt2FromMavenOverride=/old/aapt2\n",
        )

        GradleCaches.ensureProperties(rootfs)
        GradleCaches.ensureProperties(rootfs)

        val text = properties.readText()
        assertTrue(text.contains("org.gradle.jvmargs=-Xmx2g"))
        assertTrue(text.contains("org.gradle.parallel=true"))
        assertEquals(
            1,
            Regex("(?m)^.*aapt2FromMavenOverride.*$").findAll(text).count(),
        )
        assertTrue(text.contains("android.aapt2FromMavenOverride=/usr/bin/aapt2"))
        assertFalse(text.contains("/opt/android-sdk/aapt2"))
        assertFalse(text.contains("/old/aapt2"))
    }

    @Test
    fun `keeps an existing aapt2 override untouched when native aapt2 is absent`() {
        val rootfs = rootfs()
        val properties = File(rootfs, "root/.gradle/gradle.properties")
        properties.parentFile?.mkdirs()
        properties.writeText("android.aapt2FromMavenOverride=/custom/aapt2\n")

        GradleCaches.ensureProperties(rootfs)

        val text = properties.readText()
        assertTrue(text.contains("android.aapt2FromMavenOverride=/custom/aapt2"))
        assertFalse(text.contains("android.aapt2FromMavenOverride=/usr/bin/aapt2"))
    }
}

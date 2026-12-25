package com.termfold.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    @Test
    fun `update installer uses the dedicated FileProvider authority and cache path`() {
        assertEquals("com.akn.shellforge.fileprovider", UpdateManager.fileProviderAuthority())
        assertEquals(
            "com.akn.shellforge.fileprovider",
            UpdateManager.fileProviderAuthority("com.akn.shellforge"),
        )
        assertEquals("com.example.app.fileprovider", UpdateManager.fileProviderAuthority("com.example.app"))

        val manifest = listOf(
            java.io.File("src/main/AndroidManifest.xml"),
            java.io.File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }.readText()
        assertTrue(
            "Manifest must declare the dedicated .fileprovider authority",
            manifest.contains("android:authorities=\"\${applicationId}.fileprovider\""),
        )
        val paths = listOf(
            java.io.File("src/main/res/xml/file_paths.xml"),
            java.io.File("app/src/main/res/xml/file_paths.xml"),
        ).first { it.isFile }.readText()
        assertTrue("FileProvider paths must expose cached update APKs", paths.contains("path=\"updates/\""))
    }

    @Test
    fun `install permission check is required on Android 8 and newer only`() {
        assertFalse(UpdateManager.installPermissionRequired(25, canRequestPackageInstalls = false))
        assertFalse(UpdateManager.installPermissionRequired(25, canRequestPackageInstalls = true))
        assertTrue(UpdateManager.installPermissionRequired(26, canRequestPackageInstalls = false))
        assertFalse(UpdateManager.installPermissionRequired(26, canRequestPackageInstalls = true))
        assertTrue(UpdateManager.installPermissionRequired(36, canRequestPackageInstalls = false))
        assertFalse(UpdateManager.installPermissionRequired(36, canRequestPackageInstalls = true))
    }

    @Test
    fun `APK view intent grants read access and a new task`() {
        val flags = UpdateManager.installViewFlags()
        assertTrue("GRANT_READ_URI_PERMISSION flag is set", flags and 0x1 != 0)
        assertTrue("ACTIVITY_NEW_TASK flag is set", flags and 0x10000000 != 0)
        assertEquals(0x10000001, flags)
    }

    @Test
    fun `explicit callback target carries exact package and receiver class`() {
        val target = UpdateManager.explicitCallbackTarget(
            " com.akn.shellforge ",
            " com.akn.shellforge.update.InstallResultReceiver ",
        )
        assertEquals("com.akn.shellforge", target.packageName)
        assertEquals("com.akn.shellforge.update.InstallResultReceiver", target.receiverClass)
        try {
            UpdateManager.explicitCallbackTarget("", "Receiver")
            throw AssertionError("blank package must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("packageName"))
        }
        try {
            UpdateManager.explicitCallbackTarget("com.akn.shellforge", "   ")
            throw AssertionError("blank receiver must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("receiverClass"))
        }
    }

    @Test
    fun `install failure is retained on Ready state and rendered by UpdatesCard`() {
        val release = UpdateManager.Release(
            version = "2.9.4",
            name = "ShellForge 2.9.4",
            notes = "",
            url = "https://github.com/Alok153/shellforge/releases/download/v2.9.4/ShellForge.apk",
            sha256 = null,
            size = 123L,
        )
        val ready = UpdateManager.State.Ready(
            release = release,
            file = java.io.File("/tmp/ShellForge-2.9.4.apk"),
            needsPermission = true,
            installError = "Could not open the installer: permission denied",
        )
        assertEquals("Could not open the installer: permission denied", ready.installError)
        val updatesCard = listOf(
            java.io.File("src/main/java/com/termfold/app/ui/screens/UpdatesCard.kt"),
            java.io.File("app/src/main/java/com/termfold/app/ui/screens/UpdatesCard.kt"),
        ).first { it.isFile }.readText()
        assertTrue(updatesCard.contains("installError"))
        assertTrue(updatesCard.contains("update_allow_install"))
    }

    @Test
    fun `install flow safely handles permission settings Intent FileProvider and errors`() {
        val source = listOf(
            java.io.File("src/main/java/com/termfold/app/update/UpdateManager.kt"),
            java.io.File("app/src/main/java/com/termfold/app/update/UpdateManager.kt"),
        ).first { it.isFile }.readText()
        assertTrue(source.contains("canRequestPackageInstalls()"))
        assertTrue(source.contains("Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES"))
        assertTrue(source.contains("package:\${context.packageName}"))
        assertTrue(source.contains("FileProvider.getUriForFile("))
        assertTrue(source.contains("fileProviderAuthority(context.packageName)"))
        assertTrue(source.contains("installViewFlags()"))
        assertTrue(source.contains("installError = installFailureMessage"))
        // No mutable PendingIntent callback exists unless the callback Intent is explicit.
        val callback = source.substringAfter("internal fun explicitCallbackIntent").substringBefore("// The dedicated")
        assertTrue(callback.contains("setPackage(target.packageName)"))
        assertTrue(callback.contains("setClassName(target.packageName, target.receiverClass)"))
    }

    @Test
    fun `cached APK with version code at or below installed is deleted and newer cached APK kept`() {
        val dir = java.nio.file.Files.createTempDirectory("updates").toFile()
        val installedVersion = "2.9.6"
        val installedCode = 2906L
        try {
            val kept = File(dir, "ShellForge-2.9.7.apk").apply { writeText("newer") }
            val staleSame = File(dir, "ShellForge-2.9.6.apk").apply { writeText("same") }
            val staleOld = File(dir, "ShellForge-2.9.4.apk").apply { writeText("old") }
            val staleHigherNameLowerCode = File(dir, "ShellForge-2.9.8.apk").apply { writeText("bad code") }
            val stalePart = File(dir, "ShellForge-2.9.7.apk.part").apply { writeText("partial") }
            val unparsedOld = File(dir, "ShellForge-2.9.3.apk").apply { writeText("no metadata") }
            val metadata = mapOf(
                kept.name to UpdateManager.CachedApkVersion("2.9.7", 2907L),
                staleSame.name to UpdateManager.CachedApkVersion("2.9.6", 2906L),
                staleOld.name to UpdateManager.CachedApkVersion("2.9.4", 2904L),
                staleHigherNameLowerCode.name to UpdateManager.CachedApkVersion("2.9.8", 2906L),
            )

            val removed = UpdateManager.cleanUpdatesDirectory(
                dir,
                installedVersion,
                installedCode,
            ) { metadata[it.name] }

            assertTrue("stale entries were removed", removed)
            assertTrue("the newer APK must remain", kept.isFile)
            listOf(staleSame, staleOld, staleHigherNameLowerCode, stalePart, unparsedOld).forEach {
                assertFalse("${it.name} must be deleted", it.exists())
            }
            assertFalse(
                "a second cleanup has nothing to remove",
                UpdateManager.cleanUpdatesDirectory(dir, installedVersion, installedCode) { metadata[it.name] },
            )

            assertTrue("equal versionCode is stale", UpdateManager.shouldDiscardUpdate("2.9.8", 2906L, installedVersion, installedCode))
            assertTrue("lower versionCode is stale", UpdateManager.shouldDiscardUpdate("2.9.8", 2905L, installedVersion, installedCode))
            assertTrue("same version name is stale", UpdateManager.shouldDiscardUpdate("2.9.6", null, installedVersion, installedCode))
            assertFalse("newer versionCode and name is usable", UpdateManager.shouldDiscardUpdate("2.9.7", 2907L, installedVersion, installedCode))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pending update state clears every saved release key and startup purges stale caches`() {
        assertEquals(
            setOf(
                "latest_version",
                "latest_name",
                "latest_notes",
                "latest_url",
                "latest_sha",
                "latest_size",
                "latest_asset_id",
            ),
            UpdateManager.PENDING_UPDATE_KEYS.toSet(),
        )
        val source = listOf(
            File("src/main/java/com/termfold/app/update/UpdateManager.kt"),
            File("app/src/main/java/com/termfold/app/update/UpdateManager.kt"),
        ).first { it.isFile }.readText()
        assertTrue(source.contains("PENDING_UPDATE_KEYS.forEach { editor.remove(it) }"))
        assertTrue(source.contains("if (versionCode != null && versionCode <= installedVersionCode) return true"))
        assertTrue(source.contains("fun cleanStaleOnStartup(context: Context)"))
        assertTrue(source.contains("purgeIfStale(context)"))
        assertTrue(source.contains("if (isStaleRelease(app, ready.release, ready.file))"))
        assertTrue(source.contains("discardStaleUpdate(app, ready.file)"))

        val app = listOf(
            File("src/main/java/com/termfold/app/TermFoldApp.kt"),
            File("app/src/main/java/com/termfold/app/TermFoldApp.kt"),
        ).first { it.isFile }.readText()
        assertTrue("app startup cleans stale cached updates", app.contains("UpdateManager.cleanStaleOnStartup(this)"))
    }

    @Test
    fun `stale Ready state never offers Install in UpdatesCard`() {
        val card = listOf(
            File("src/main/java/com/termfold/app/ui/screens/UpdatesCard.kt"),
            File("app/src/main/java/com/termfold/app/ui/screens/UpdatesCard.kt"),
        ).first { it.isFile }.readText()
        assertTrue(card.contains("UpdateManager.isStaleReady(context, it)"))
        assertTrue(card.contains("if (readyIsStale)"))
        assertTrue(card.contains("stringResource(R.string.update_latest)"))
        assertTrue(card.contains("listOf(stringResource(R.string.update_check)"))
    }
}

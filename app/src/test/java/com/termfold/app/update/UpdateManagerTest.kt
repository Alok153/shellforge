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
    fun `update installer uses an explicit PackageInstaller receiver and no FileProvider`() {
        val manifest = listOf(
            java.io.File("src/main/AndroidManifest.xml"),
            java.io.File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }.readText()
        assertTrue(
            "Manifest must declare the explicit non-exported update receiver",
            manifest.contains("android:name=\".update.UpdateInstallReceiver\"") &&
                manifest.contains("android:exported=\"false\""),
        )
        assertFalse(
            "v2.9.7 no longer exposes a dedicated FileProvider for update APKs",
            manifest.contains("\${applicationId}.fileprovider"),
        )
        val paths = listOf(
            java.io.File("src/main/res/xml/file_paths.xml"),
            java.io.File("app/src/main/res/xml/file_paths.xml"),
        ).first { it.isFile }.readText()
        assertFalse("FileProvider paths no longer expose update APKs", paths.contains("updates/"))

        val receiverFile = listOf(
            java.io.File("src/main/java/com/termfold/app/update/UpdateInstallReceiver.kt"),
            java.io.File("app/src/main/java/com/termfold/app/update/UpdateInstallReceiver.kt"),
        ).first { it.isFile }.readText()
        assertTrue(receiverFile.contains("STATUS_PENDING_USER_ACTION"))
        assertTrue(
            receiverFile.contains(
                "IntentCompat.getParcelableExtra(\n                intent,\n                Intent.EXTRA_INTENT,",
            ) ||
                receiverFile.contains("IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT"),
        )
        assertTrue(receiverFile.contains("Intent.FLAG_ACTIVITY_NEW_TASK"))
        assertTrue(receiverFile.contains("PackageInstaller.EXTRA_STATUS_MESSAGE"))
        assertTrue(receiverFile.contains("UpdateManager.onInstallStatus"))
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
    fun `downloaded APK validation checks file size ZIP magic SHA and archive identity`() {
        val dir = java.nio.file.Files.createTempDirectory("apk-validation").toFile()
        try {
            assertFalse(
                "missing APK is rejected",
                UpdateManager.validateApkFile(File(dir, "missing.apk")).valid,
            )
            val empty = File(dir, "empty.apk").apply { writeBytes(ByteArray(0)) }
            assertFalse(UpdateManager.validateApkFile(empty).valid)
            val notZip = File(dir, "not-zip.apk").apply { writeBytes("not an apk".toByteArray()) }
            assertFalse(UpdateManager.validateApkFile(notZip).valid)

            val apkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x08, 0x00)
            val apk = File(dir, "ShellForge-2.9.7.apk").apply { writeBytes(apkBytes) }
            assertTrue("PK 03 04 ZIP magic is accepted", UpdateManager.validateApkFile(apk).valid)
            assertFalse(
                "expected release size must match exactly",
                UpdateManager.validateApkFile(apk, expectedSize = apkBytes.size + 1L).valid,
            )
            assertTrue(UpdateManager.validateApkFile(apk, expectedSize = apkBytes.size.toLong()).valid)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(apkBytes)
                .joinToString("") { "%02x".format(it) }
            assertTrue(UpdateManager.validateApkFile(apk, expectedSize = apkBytes.size.toLong(), expectedSha256 = digest).valid)
            assertFalse(
                "SHA-256 mismatch is rejected",
                UpdateManager.validateApkFile(apk, expectedSha256 = "0".repeat(64)).valid,
            )

            assertTrue(
                UpdateManager.validateArchiveIdentity(
                    "com.akn.shellforge",
                    2907L,
                    "com.akn.shellforge",
                    2906L,
                ).valid,
            )
            assertFalse(
                "a different package name is rejected",
                UpdateManager.validateArchiveIdentity(
                    "com.example.impostor",
                    2907L,
                    "com.akn.shellforge",
                    2906L,
                ).valid,
            )
            assertFalse(
                "equal versionCode is not an update",
                UpdateManager.validateArchiveIdentity(
                    "com.akn.shellforge",
                    2906L,
                    "com.akn.shellforge",
                    2906L,
                ).valid,
            )
            assertFalse(
                "lower versionCode is rejected",
                UpdateManager.validateArchiveIdentity(
                    "com.akn.shellforge",
                    2905L,
                    "com.akn.shellforge",
                    2906L,
                ).valid,
            )
        } finally {
            dir.deleteRecursively()
        }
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
    fun `install flow validates APK then commits an explicit PackageInstaller session`() {
        val source = listOf(
            java.io.File("src/main/java/com/termfold/app/update/UpdateManager.kt"),
            java.io.File("app/src/main/java/com/termfold/app/update/UpdateManager.kt"),
        ).first { it.isFile }.readText()
        assertTrue(source.contains("canRequestPackageInstalls()"))
        assertTrue(source.contains("Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES"))
        assertTrue(source.contains("package:\${context.packageName}"))
        assertTrue(source.contains("validateDownloadedApk(app, ready.file, ready.release)"))
        assertTrue(source.contains("getPackageArchiveInfo(file.absolutePath, 0)"))
        assertTrue(source.contains("longVersionCode"))
        assertTrue(source.contains("expectedPackageName = context.packageName"))
        assertTrue(source.contains("BuildConfig.VERSION_CODE.toLong()"))
        assertTrue(source.contains("R.string.update_apk_corrupt"))
        assertTrue(source.contains("needsRedownload = true"))
        assertTrue(source.contains("PackageInstaller.SessionParams.MODE_FULL_INSTALL"))
        assertTrue(source.contains("setAppPackageName(app.packageName)"))
        assertTrue(source.contains("setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)"))
        assertTrue(source.contains("Build.VERSION_CODES.S"))
        assertTrue(source.contains("installer.mySessions"))
        assertTrue(source.contains("installer.abandonSession(info.sessionId)"))
        assertTrue(source.contains("session.openWrite(\"base.apk\", 0L, ready.file.length())"))
        assertTrue(source.contains("session.fsync(out)"))
        assertTrue(source.contains("PendingIntent.getBroadcast("))
        assertTrue(source.contains("PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE"))
        assertTrue(source.contains("explicitCallbackIntent("))
        assertTrue(source.contains("UpdateInstallReceiver::class.java.name"))
        assertTrue(source.contains("session.commit(pendingIntent.intentSender)"))
        assertTrue(source.contains("LocalLlmErrors.sanitizeText"))
        assertTrue(source.contains("EXTRA_STATUS_MESSAGE") || source.contains("onInstallStatus"))
        // No legacy FileProvider / ACTION_VIEW handoff remains.
        assertFalse(source.contains("FileProvider"))
        assertFalse(source.contains("ACTION_VIEW"))
        assertFalse(source.contains("installViewFlags"))
        val callback = source.substringAfter("internal fun explicitCallbackIntent").substringBefore("/** Android 8+")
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
    fun `receiver install failures persist across process recreation and render in UpdatesCard`() {
        val source = listOf(
            java.io.File("src/main/java/com/termfold/app/update/UpdateManager.kt"),
            java.io.File("app/src/main/java/com/termfold/app/update/UpdateManager.kt"),
        ).first { it.isFile }.readText()
        assertTrue("receiver failure message key is stored", source.contains("INSTALL_ERROR_KEY = \"install_error\""))
        assertTrue("failure is persisted with commit", source.contains("persistInstallError(app, message)"))
        assertTrue("restore surfaces persisted failure", source.contains("State.InstallFailed(installError)"))
        val receiver = listOf(
            java.io.File("src/main/java/com/termfold/app/update/UpdateInstallReceiver.kt"),
            java.io.File("app/src/main/java/com/termfold/app/update/UpdateInstallReceiver.kt"),
        ).first { it.isFile }.readText()
        assertTrue(receiver.contains("PackageInstaller.EXTRA_STATUS_MESSAGE"))
        assertTrue(receiver.contains("UpdateManager.onInstallStatus(context, status, statusMessage)"))
        val card = listOf(
            java.io.File("src/main/java/com/termfold/app/ui/screens/UpdatesCard.kt"),
            java.io.File("app/src/main/java/com/termfold/app/ui/screens/UpdatesCard.kt"),
        ).first { it.isFile }.readText()
        assertTrue(card.contains("is State.InstallFailed -> Body(s.message, error = true)"))
        assertTrue(card.contains("is State.InstallFailed -> listOf(stringResource(R.string.update_check)"))
        assertTrue(card.contains("s.needsRedownload"))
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

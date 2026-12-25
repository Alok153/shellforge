package com.termfold.app.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.termfold.app.BuildConfig
import com.termfold.app.R
import com.termfold.app.core.EnvVault
import com.termfold.app.llm.LocalLlmErrors
import com.termfold.app.shell.ShellPaths
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Checks GitHub for a newer ShellForge, downloads it and hands it to Android's installer.
 *
 * Only this project's own releases are used: the release list comes from the GitHub API for
 * [REPO], the APK must be one of that release's assets under the same repository, its SHA-256 is
 * checked against the one printed in the release notes, and it must be signed with ShellForge's
 * release certificate. Android's installer then asks the user before anything is replaced.
 */
object UpdateManager {

    private const val TAG = "UpdateManager"

    /**
     * The one place to change where updates come from. Keep this pointed at ShellForge, never at
     * the TermFold upstream: an APK from another project would carry a different signing key and
     * must be rejected by [signedByUs].
     */
    const val REPO = "Alok153/shellforge"
    private const val API_ROOT = "https://api.github.com/repos/$REPO"
    private const val API_ASSET_PREFIX = "$API_ROOT/releases/assets/"
    private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
    internal const val NOT_FOUND_MESSAGE =
        "No release found at github.com/Alok153/shellforge (publish a GitHub release, or add GITHUB_TOKEN in API Keys if the repo is private)."
    private const val PREFS = "updates"
    private const val INSTALL_ERROR_KEY = "install_error"

    /** The release certificate for com.akn.shellforge, as a SHA-256 hex digest (lowercase). */
    private const val EXPECTED_CERT_SHA256 =
        "044b63bdd877c239f4866bdbee14f89a2725abeea9f9349104ed89bfc2a031d7"

    /** How long a result is trusted before the launch-time check asks GitHub again. */
    private const val CHECK_EVERY_MS = 12L * 60 * 60 * 1000

    /** Saved pending-update keys; all are cleared together once a cached update is stale. */
    internal val PENDING_UPDATE_KEYS = listOf(
        "latest_version",
        "latest_name",
        "latest_notes",
        "latest_url",
        "latest_sha",
        "latest_size",
        "latest_asset_id",
    )

    internal data class CachedApkVersion(
        val versionName: String?,
        val versionCode: Long?,
    )

    data class Release(
        val version: String,
        val name: String,
        val notes: String,
        val url: String,
        val sha256: String?,
        val size: Long,
        val assetId: Long = 0L,
    )

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: Release) : State
        data class Downloading(val release: Release, val fraction: Float) : State

        /** [needsPermission] is set when Android first has to be told that this app may install. */
        data class Ready(
            val release: Release,
            val file: File,
            val needsPermission: Boolean = false,
            /** Actionable install-launch failure shown in Updates instead of crashing the app. */
            val installError: String? = null,
            /** The downloaded file failed pre-install validation and was deleted. */
            val needsRedownload: Boolean = false,
        ) : State
        data class Failed(val message: String) : State
        /** PackageInstaller callback failure surfaced in Settings / Updates. */
        data class InstallFailed(val message: String) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _hasUpdate = MutableStateFlow(false)

    /** True while a newer version is known, for the dot on the Settings tab. */
    val hasUpdate: StateFlow<Boolean> = _hasUpdate.asStateFlow()

    private var restored = false

    /** Picks up what the last check found, so the dot survives a restart without a network call. */
    private fun restore(context: Context) {
        purgeIfStale(context)
        if (restored) return
        restored = true
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val installError = prefs.getString(INSTALL_ERROR_KEY, null)?.takeIf { it.isNotBlank() }
        val version = prefs.getString("latest_version", null)
        if (version == null) {
            // A PackageInstaller failure was reported while the process was gone/recreated.
            if (installError != null && _state.value == State.Idle) {
                _state.value = State.InstallFailed(installError)
            }
            return
        }
        if (shouldDiscardUpdate(version, null)) {
            clearPendingUpdate(context)
            clearPersistedInstallError(context)
            _hasUpdate.value = false
            if (_state.value == State.Idle) _state.value = State.UpToDate
            return
        }
        _hasUpdate.value = true
        if (_state.value == State.Idle) {
            _state.value = if (installError != null) {
                State.InstallFailed(installError)
            } else {
                State.Available(
                    Release(
                        version = version,
                        name = prefs.getString("latest_name", "AKN Foundry $version").orEmpty(),
                        notes = prefs.getString("latest_notes", "").orEmpty(),
                        url = prefs.getString("latest_url", "").orEmpty(),
                        sha256 = prefs.getString("latest_sha", null),
                        size = prefs.getLong("latest_size", 0L),
                        assetId = prefs.getLong("latest_asset_id", 0L),
                    )
                )
            }
        }
    }

    /** App-start cleanup so stale cached updates do not linger before Settings is opened. */
    fun cleanStaleOnStartup(context: Context) {
        runCatching { purgeIfStale(context.applicationContext) }
            .onFailure { Log.w(TAG, "Stale update cleanup failed", it) }
    }

    /** Checks at most every [CHECK_EVERY_MS]; for app start and for opening Settings. */
    fun checkIfDue(context: Context) {
        val app = context.applicationContext
        restore(app)
        val last = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("checked_at", 0L)
        if (System.currentTimeMillis() - last >= CHECK_EVERY_MS) check(app, quiet = true)
    }

    /** Asks GitHub for the newest release. [quiet] keeps failures out of the UI (a launch-time check). */
    fun check(context: Context, quiet: Boolean = false) {
        val app = context.applicationContext
        restore(app)
        val now = _state.value
        if (now is State.Checking || now is State.Downloading) return
        if (!quiet) {
            clearPersistedInstallError(app)
            _state.value = State.Checking
        }
        scope.launch {
            try {
                val token = githubToken(app)
                val release = fetchLatest(token)
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                prefs.edit().putLong("checked_at", System.currentTimeMillis()).apply()
                if (isNewer(release.version, BuildConfig.VERSION_NAME)) {
                    clearPersistedInstallError(app)
                    prefs.edit()
                        .putString("latest_version", release.version)
                        .putString("latest_name", release.name)
                        .putString("latest_notes", release.notes)
                        .putString("latest_url", release.url)
                        .putString("latest_sha", release.sha256)
                        .putLong("latest_size", release.size)
                        .putLong("latest_asset_id", release.assetId)
                        .apply()
                    _hasUpdate.value = true
                    val ready = downloaded(app, release)
                    _state.value = if (ready != null) {
                        State.Ready(release, ready)
                    } else if (_state.value == State.UpToDate) {
                        State.UpToDate
                    } else {
                        State.Available(release)
                    }
                } else {
                    clearPendingUpdate(app)
                    clearPersistedInstallError(app)
                    cleanUp(app)
                    _hasUpdate.value = false
                    _state.value = State.UpToDate
                }
            } catch (error: Exception) {
                Log.w(TAG, "Update check failed", error)
                if (!quiet) _state.value = State.Failed(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    /** Downloads the release that [State.Available] describes. */
    fun download(context: Context) {
        val app = context.applicationContext
        val current = _state.value
        val release = (current as? State.Available)?.release ?: (current as? State.Failed)?.let { latestKnown(app) } ?: return
        if (shouldDiscardUpdate(release.version, null)) {
            discardStaleUpdate(app)
            return
        }
        clearPersistedInstallError(app)
        scope.launch {
            try {
                if (shouldDiscardUpdate(release.version, null)) {
                    discardStaleUpdate(app)
                    return@launch
                }
                _state.value = State.Downloading(release, 0f)
                val file = fetchApk(app, release, githubToken(app)) { _state.value = State.Downloading(release, it) }
                if (isStaleRelease(app, release, file)) {
                    discardStaleUpdate(app, file)
                    return@launch
                }
                _state.value = State.Ready(release, file)
            } catch (error: Exception) {
                if (error is StaleUpdateException || shouldDiscardUpdate(release.version, null)) {
                    discardStaleUpdate(app)
                } else {
                    Log.w(TAG, "Update download failed", error)
                    _state.value = State.Failed(error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    /**
     * Exact route for any `PackageInstaller` / Android 14+ `PendingIntent` callback we ever need:
     * an explicit package + receiver class, never an implicit action Intent. Kept pure for JVM tests.
     */
    internal data class ExplicitCallbackTarget(
        val packageName: String,
        val receiverClass: String,
    )

    internal fun explicitCallbackTarget(
        packageName: String,
        receiverClass: String,
    ): ExplicitCallbackTarget {
        val pkg = packageName.trim()
        val cls = receiverClass.trim()
        require(pkg.isNotEmpty()) { "callback packageName must not be blank" }
        require(cls.isNotEmpty()) { "callback receiverClass must not be blank" }
        return ExplicitCallbackTarget(pkg, cls)
    }

    /**
     * Builds the explicit callback Intent used with `PendingIntent` (including `FLAG_MUTABLE` on
     * Android 14–17). Android requires the exact package and receiver class, never only an action.
     */
    internal fun explicitCallbackIntent(packageName: String, receiverClass: String): Intent {
        val target = explicitCallbackTarget(packageName, receiverClass)
        return Intent()
            .setPackage(target.packageName)
            .setClassName(target.packageName, target.receiverClass)
    }

    /** Android 8+ requires the per-app "install unknown apps" grant before launching an APK. */
    internal fun installPermissionRequired(sdkInt: Int, canRequestPackageInstalls: Boolean): Boolean =
        sdkInt >= Build.VERSION_CODES.O && !canRequestPackageInstalls

    internal data class ApkValidation(
        val valid: Boolean,
        val reason: String = "",
    )

    /** Pure file checks used before creating a PackageInstaller session. */
    internal fun validateApkFile(
        file: File,
        expectedSize: Long = 0L,
        expectedSha256: String? = null,
    ): ApkValidation {
        if (!file.isFile) return ApkValidation(false, "missing")
        val length = file.length()
        if (length <= 0L) return ApkValidation(false, "empty")
        if (expectedSize > 0L && length != expectedSize) return ApkValidation(false, "size")
        val magic = ByteArray(4)
        val read = runCatching { file.inputStream().use { it.read(magic) } }.getOrDefault(-1)
        val zipMagic = read == 4 &&
            magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
            magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte()
        if (!zipMagic) return ApkValidation(false, "zip")
        if (!expectedSha256.isNullOrBlank()) {
            val expected = expectedSha256.trim().lowercase()
            val actual = runCatching { sha256(file) }.getOrNull()
            if (actual != expected) return ApkValidation(false, "sha256")
        }
        return ApkValidation(true)
    }

    internal fun validateArchiveIdentity(
        packageName: String?,
        versionCode: Long,
        expectedPackageName: String,
        installedVersionCode: Long,
    ): ApkValidation {
        if (packageName != expectedPackageName) return ApkValidation(false, "package")
        if (versionCode <= installedVersionCode) return ApkValidation(false, "version")
        return ApkValidation(true)
    }

    /** Validates the downloaded update APK before handing it to PackageInstaller. */
    @Suppress("DEPRECATION")
    internal fun validateDownloadedApk(context: Context, file: File, release: Release): ApkValidation {
        val basic = validateApkFile(file, release.size, release.sha256)
        if (!basic.valid) return basic
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            ?: return ApkValidation(false, "archive")
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        return validateArchiveIdentity(
            packageName = info.packageName,
            versionCode = versionCode,
            expectedPackageName = context.packageName,
            installedVersionCode = BuildConfig.VERSION_CODE.toLong(),
        )
    }

    private fun abandonOpenSessions(installer: PackageInstaller, packageName: String) {
        runCatching {
            installer.mySessions.forEach { info ->
                if (info.appPackageName == packageName) {
                    runCatching { installer.abandonSession(info.sessionId) }
                }
            }
        }
    }

    /** Installs the validated update in-app through a PackageInstaller session. */
    fun install(context: Context) {
        val ready = _state.value as? State.Ready ?: return
        val app = context.applicationContext
        if (isStaleRelease(app, ready.release, ready.file)) {
            discardStaleUpdate(app, ready.file)
            return
        }
        clearPersistedInstallError(app)
        val needsPermission = try {
            installPermissionRequired(
                Build.VERSION.SDK_INT,
                app.packageManager.canRequestPackageInstalls(),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Install permission check failed", t)
            _state.value = ready.copy(installError = installFailureMessage(app, t))
            return
        }
        if (needsPermission) {
            // Android keeps a per-app switch for installing; send the user to it once.
            _state.value = ready.copy(needsPermission = true, installError = null)
            try {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(settingsIntent)
            } catch (t: Throwable) {
                Log.w(TAG, "Unknown-sources settings launch failed", t)
                _state.value = ready.copy(
                    needsPermission = true,
                    installError = installFailureMessage(app, t),
                )
            }
            return
        }
        val validation = try {
            validateDownloadedApk(app, ready.file, ready.release)
        } catch (t: Throwable) {
            Log.w(TAG, "APK validation failed", t)
            ApkValidation(false, "validation")
        }
        if (!validation.valid) {
            runCatching { ready.file.delete() }
            cleanUp(app)
            _state.value = ready.copy(
                needsPermission = false,
                installError = app.getString(R.string.update_apk_corrupt),
                needsRedownload = true,
            )
            return
        }
        try {
            val installer = app.packageManager.packageInstaller
            abandonOpenSessions(installer, app.packageName)
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(app.packageName)
                setSize(ready.file.length())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
            }
            val sessionId = installer.createSession(params)
            try {
                installer.openSession(sessionId).use { session ->
                    FileInputStream(ready.file).use { input ->
                        session.openWrite("base.apk", 0L, ready.file.length()).use { out ->
                            input.copyTo(out, 1 shl 16)
                            out.flush()
                            session.fsync(out)
                        }
                    }
                    val callbackIntent = explicitCallbackIntent(
                        app.packageName,
                        UpdateInstallReceiver::class.java.name,
                    )
                    val pendingIntent = PendingIntent.getBroadcast(
                        app,
                        sessionId,
                        callbackIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                    session.commit(pendingIntent.intentSender)
                }
            } catch (t: Throwable) {
                runCatching { installer.abandonSession(sessionId) }
                throw t
            }
            _state.value = ready.copy(
                needsPermission = false,
                installError = null,
                needsRedownload = false,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "APK installer session failed", t)
            _state.value = ready.copy(
                needsPermission = false,
                installError = installFailureMessage(app, t),
            )
        }
    }

    /** Result callback from [UpdateInstallReceiver] (also used for launch failures). */
    internal fun onInstallStatus(context: Context, status: Int, statusMessage: String?) {
        val app = context.applicationContext
        when {
            status == PackageInstaller.STATUS_SUCCESS -> {
                clearPersistedInstallError(app)
                val current = _state.value
                if (current is State.Ready) {
                    _state.value = current.copy(
                        needsPermission = false,
                        installError = null,
                        needsRedownload = false,
                    )
                }
            }
            status < 0 -> Unit // STATUS_PENDING_USER_ACTION handled by the receiver.
            else -> {
                val detail = LocalLlmErrors.sanitizeText(statusMessage.orEmpty()).trim().take(240)
                    .ifBlank { app.getString(R.string.update_install_failed_generic) }
                val message = app.getString(R.string.update_install_status_failed, detail)
                persistInstallError(app, message)
                val current = _state.value
                _state.value = when (current) {
                    is State.Ready -> current.copy(needsPermission = false, installError = message)
                    else -> State.InstallFailed(message)
                }
            }
        }
    }

    private fun persistInstallError(context: Context, message: String) {
        // commit() so the receiver's failure survives process death right after the broadcast.
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(INSTALL_ERROR_KEY, message)
                .commit()
        }
    }

    private fun clearPersistedInstallError(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(INSTALL_ERROR_KEY)
                .commit()
        }
    }

    private fun installFailureMessage(app: Context, error: Throwable): String {
        val detail = LocalLlmErrors.sanitizeText(error.message).take(160)
        return if (detail.isBlank()) {
            app.getString(R.string.update_install_failed_generic)
        } else {
            app.getString(R.string.update_install_failed, detail)
        }
    }

    private fun latestKnown(context: Context): Release? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = prefs.getString("latest_version", null) ?: return null
        return Release(
            version, prefs.getString("latest_name", "").orEmpty(), prefs.getString("latest_notes", "").orEmpty(),
            prefs.getString("latest_url", "").orEmpty(), prefs.getString("latest_sha", null), prefs.getLong("latest_size", 0L),
            prefs.getLong("latest_asset_id", 0L),
        )
    }

    private fun fetchLatest(token: String?): Release {
        val json = httpGet("$API_ROOT/releases/latest", token)
        val root = JSONObject(json)
        val tag = root.getString("tag_name")
        val assets = root.getJSONArray("assets")
        var url: String? = null
        var size = 0L
        var assetId = 0L
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.getString("name").endsWith(".apk", ignoreCase = true)) {
                url = asset.getString("browser_download_url")
                size = asset.optLong("size", 0L)
                assetId = asset.optLong("id", 0L)
                break
            }
        }
        if (url == null) throw IOException("The release has no APK attached.")
        if (!url.startsWith(DOWNLOAD_PREFIX)) throw IOException("The release points outside this project; not downloading.")
        val body = root.optString("body", "")
        val sha = Regex("""SHA-256\s+([0-9a-fA-F]{64})""").find(body)?.groupValues?.get(1)?.lowercase()
        return Release(
            version = tag.removePrefix("v"),
            name = root.optString("name", tag),
            notes = tidyNotes(body),
            url = url,
            sha256 = sha,
            size = size,
            assetId = assetId,
        )
    }

    /** The release notes as plain text, without markdown marks or the checksum line. */
    private fun tidyNotes(body: String): String =
        body.lines()
            .filterNot { it.contains("SHA-256") }
            .joinToString("\n") { it.replace("**", "").replace("`", "").trimEnd().removePrefix("### ").removePrefix("- ") }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
            .take(1200)

    private fun httpGet(address: String, token: String?): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "ShellForge/${BuildConfig.VERSION_NAME}")
        if (!token.isNullOrBlank()) {
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            if (connection.responseCode == 404) {
                throw IOException(NOT_FOUND_MESSAGE)
            }
            if (connection.responseCode != 200) throw IOException("GitHub answered ${connection.responseCode}.")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** Reads the GitHub token from the same API Keys vault the rest of ShellForge uses. */
    internal fun githubToken(context: Context): String? = runCatching {
        githubToken(EnvVault.load(ShellPaths.rootfsDir(context)))
    }.getOrNull()

    /** Prefer GITHUB_TOKEN (the key Settings exposes), but accept GH_TOKEN set by hand. */
    internal fun githubToken(values: Map<String, String>): String? =
        values["GITHUB_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: values["GH_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() }

    private fun updatesDir(context: Context): File = File(context.cacheDir, "updates").apply { mkdirs() }

    private fun apkFile(context: Context, release: Release) = File(updatesDir(context), "ShellForge-${release.version}.apk")

    private class StaleUpdateException : IOException()

    /**
     * True when an update cannot be newer than the running build: its APK versionCode is at or
     * below [installedVersionCode], or its version name is not newer than [installedVersionName].
     */
    internal fun shouldDiscardUpdate(
        versionName: String?,
        versionCode: Long?,
        installedVersionName: String = BuildConfig.VERSION_NAME,
        installedVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    ): Boolean {
        if (versionCode != null && versionCode <= installedVersionCode) return true
        val name = versionName?.trim()?.removePrefix("v").orEmpty()
        return if (name.isEmpty()) versionCode == null else !isNewer(name, installedVersionName)
    }

    /**
     * Removes unfinished `.part` files and cached APKs whose archive metadata (versionCode /
     * versionName) or filename version is not newer than the installed app. Pure and JVM-testable.
     */
    internal fun cleanUpdatesDirectory(
        dir: File,
        installedVersionName: String = BuildConfig.VERSION_NAME,
        installedVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
        metadata: (File) -> CachedApkVersion? = { null },
    ): Boolean {
        var removed = false
        dir.listFiles()?.forEach { file ->
            val stale = when {
                file.name.endsWith(".part", ignoreCase = true) -> true
                else -> {
                    val fromName = file.name.removePrefix("ShellForge-").removeSuffix(".apk")
                    val info = if (file.name.endsWith(".apk", ignoreCase = true)) {
                        runCatching { metadata(file) }.getOrNull()
                    } else {
                        null
                    }
                    if (info == null) {
                        !isNewer(fromName, installedVersionName)
                    } else {
                        shouldDiscardUpdate(
                            info.versionName?.takeIf { it.isNotBlank() } ?: fromName,
                            info.versionCode,
                            installedVersionName,
                            installedVersionCode,
                        )
                    }
                }
            }
            if (stale && file.delete()) removed = true
        }
        return removed
    }

    @Suppress("DEPRECATION")
    private fun apkVersion(context: Context, apk: File): CachedApkVersion? = runCatching {
        if (!apk.isFile) return@runCatching null
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: return@runCatching null
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        CachedApkVersion(info.versionName, code)
    }.getOrNull()

    private fun isStaleCachedFile(context: Context, file: File, release: Release? = null): Boolean {
        if (!file.isFile) return true
        val info = apkVersion(context, file)
        val versionName = info?.versionName?.takeIf { it.isNotBlank() }
            ?: release?.version
            ?: file.name.removePrefix("ShellForge-").removeSuffix(".apk")
        return shouldDiscardUpdate(versionName, info?.versionCode)
    }

    /** True when [release] (or its downloaded [file]) is not newer than the running build. */
    internal fun isStaleRelease(context: Context, release: Release, file: File? = null): Boolean {
        val installedCode = BuildConfig.VERSION_CODE.toLong()
        if (shouldDiscardUpdate(release.version, null, BuildConfig.VERSION_NAME, installedCode)) return true
        if (file == null) return false
        if (!file.isFile) return true
        val info = apkVersion(context, file) ?: return false
        return shouldDiscardUpdate(
            info.versionName?.takeIf { it.isNotBlank() } ?: release.version,
            info.versionCode,
            BuildConfig.VERSION_NAME,
            installedCode,
        )
    }

    /** UI guard: a stale `Ready` state must never offer Install. */
    internal fun isStaleReady(context: Context, ready: State.Ready): Boolean {
        if (shouldDiscardUpdate(ready.release.version, null)) return true
        // A deleted corrupt APK is intentionally missing while the error + Check action remain.
        if (ready.needsRedownload) return false
        return isStaleRelease(context, ready.release, ready.file)
    }

    private fun clearPendingUpdate(context: Context) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        PENDING_UPDATE_KEYS.forEach { editor.remove(it) }
        editor.apply()
    }

    private fun discardStaleUpdate(context: Context, file: File? = null) {
        if (file != null && file.exists()) file.delete()
        cleanUpdatesDirectory(updatesDir(context)) { apkVersion(context, it) }
        clearPendingUpdate(context)
        clearPersistedInstallError(context)
        _hasUpdate.value = false
        _state.value = State.UpToDate
    }

    /**
     * Compares cached APKs and pending preferences against the installed versionCode/versionName,
     * deleting anything at or below the running app and showing UpToDate. Called on app startup,
     * screen load ([checkIfDue]) and before start/download/install.
     */
    internal fun purgeIfStale(context: Context): Boolean {
        val app = context.applicationContext
        val installedCode = BuildConfig.VERSION_CODE.toLong()
        val current = _state.value
        var staleFound = false
        var clearPending = false

        if (current !is State.Downloading) {
            if (cleanUpdatesDirectory(updatesDir(app)) { apkVersion(app, it) }) {
                staleFound = true
                clearPending = true
            }
        }

        val pending = latestKnown(app)
        if (pending != null &&
            shouldDiscardUpdate(pending.version, null, BuildConfig.VERSION_NAME, installedCode)
        ) {
            clearPending = true
            staleFound = true
        }

        val stateNeedsReset = when (current) {
            is State.Available -> shouldDiscardUpdate(current.release.version, null, BuildConfig.VERSION_NAME, installedCode)
            is State.Downloading -> shouldDiscardUpdate(current.release.version, null, BuildConfig.VERSION_NAME, installedCode)
            is State.Ready -> isStaleReady(app, current)
            else -> false
        }
        if (stateNeedsReset) staleFound = true

        if (clearPending) clearPendingUpdate(app)
        if (stateNeedsReset) {
            discardStaleUpdate(app, (current as? State.Ready)?.file)
        } else if (staleFound) {
            if (current is State.Idle) {
                _hasUpdate.value = false
                _state.value = State.UpToDate
            } else if (current is State.UpToDate) {
                _hasUpdate.value = false
            }
        }
        return staleFound
    }

    /** The APK for [release] if an earlier download finished and still checks out. */
    private fun downloaded(context: Context, release: Release): File? {
        if (shouldDiscardUpdate(release.version, null)) {
            discardStaleUpdate(context)
            return null
        }
        val file = apkFile(context, release)
        if (!file.isFile) return null
        if (isStaleCachedFile(context, file, release)) {
            file.delete()
            discardStaleUpdate(context)
            return null
        }
        if (release.sha256 != null && sha256(file) != release.sha256) {
            file.delete()
            return null
        }
        return file
    }

    private fun fetchApk(
        context: Context,
        release: Release,
        token: String?,
        onProgress: (Float) -> Unit,
    ): File {
        downloaded(context, release)?.let { return it }
        if (!release.url.startsWith(DOWNLOAD_PREFIX)) throw IOException("Refusing to download from outside this project.")
        cleanUp(context)
        val target = apkFile(context, release)
        val part = File(target.parentFile, target.name + ".part")
        // The API asset endpoint is the only one that reliably serves private release assets with
        // a token. Public releases work there too, so use it whenever GitHub gave us an asset id.
        val address = if (release.assetId > 0) "$API_ASSET_PREFIX${release.assetId}" else release.url
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "ShellForge/${BuildConfig.VERSION_NAME}")
        connection.setRequestProperty("Accept", "application/octet-stream")
        if (!token.isNullOrBlank()) {
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            if (connection.responseCode != 200) throw IOException("The download failed (${connection.responseCode}).")
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: release.size
            var read = 0L
            var lastReported = -1
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        read += n
                        if (total > 0) {
                            val percent = (read * 100 / total).toInt()
                            if (percent != lastReported) {
                                lastReported = percent
                                onProgress((read.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
            if (total > 0 && read != total) throw IOException("The download was cut short.")
        } catch (error: Exception) {
            part.delete()
            throw error
        } finally {
            connection.disconnect()
        }

        if (!release.isNewerThanRunning()) {
            part.delete()
            throw StaleUpdateException()
        }
        if (release.sha256 != null && sha256(part) != release.sha256) {
            part.delete()
            throw IOException("The download does not match the checksum in the release notes; discarded.")
        }
        if (!signedByUs(context, part)) {
            part.delete()
            throw IOException("The download is not signed with AKN Foundry's release key; discarded.")
        }
        val archive = apkVersion(context, part)
        if (archive != null && shouldDiscardUpdate(
                archive.versionName?.takeIf { it.isNotBlank() } ?: release.version,
                archive.versionCode,
            )
        ) {
            part.delete()
            throw StaleUpdateException()
        }
        target.delete()
        if (!part.renameTo(target)) throw IOException("Could not store the download.")
        return target
    }

    private fun Release.isNewerThanRunning(): Boolean =
        !shouldDiscardUpdate(version, null)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * True only when the downloaded APK is signed with ShellForge's release certificate. The
     * digest is pinned in [EXPECTED_CERT_SHA256], not read from whatever app happens to be
     * installed, so a TermFold or other upstream APK can never be accepted as an update.
     */
    @Suppress("DEPRECATION")
    private fun signedByUs(context: Context, apk: File): Boolean = runCatching {
        val signatures = context.packageManager
            .getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
            ?.signatures
            ?: return false
        signatures.any { signature ->
            sha256(signature.toByteArray()).equals(EXPECTED_CERT_SHA256, ignoreCase = true)
        }
    }.getOrDefault(false)

    /** Removes APKs of versions that are not newer than the installed one, and unfinished downloads. */
    private fun cleanUp(context: Context) {
        cleanUpdatesDirectory(updatesDir(context)) { apkVersion(context, it) }
    }

    /** True when [candidate] is a higher dotted version than [current]. */
    internal fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").split('.', '-').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}

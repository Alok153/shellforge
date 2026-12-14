package com.termfold.app.sandbox

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.system.Os
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/** Metadata shown before an APK is handed to a slot. */
data class SandboxApk(
    val path: String,
    val packageName: String,
    val label: String,
    val versionName: String,
    val sizeBytes: Long,
    val minSdk: Int,
) {
    val subtitle: String
        get() = buildString {
            append(packageName)
            if (versionName.isNotBlank()) append(" · ").append(versionName)
            if (minSdk > 0) append(" · minSdk ").append(minSdk)
        }
}

/**
 * Copies an APK into app-private cache and reads its manifest.
 *
 * `PackageManager.getPackageArchiveInfo` only accepts a real path, so a SAF content URI has to be
 * materialized first. The copy never enters the project tree and is replaced on the next install.
 * Both the system picker (`read(context, uri)`) and the guest-side `shellforge-sandbox install`
 * command (`read(context, file)`) end up in the same cache file, so the two paths cannot diverge.
 */
object SandboxApkReader {

    private const val MAX_BYTES = 1_500L * 1024 * 1024
    private const val FILE_NAME = "selected.apk"
    private const val TAG = "SandboxApkReader"

    fun read(context: Context, uri: Uri): Result<SandboxApk> = runCatching {
        val target = target(context)
        val temp = File(target.parentFile, "$FILE_NAME.tmp")
        val input = context.contentResolver.openInputStream(uri)
            ?: error("The selected file could not be opened")
        input.use { stream -> copy(stream, temp) }
        finish(temp, target)
        metadata(context, target)
    }

    /**
     * Installs an APK that already lives in the guest filesystem. It is copied even when the
     * source sits in the same cache directory, because the slot only ever reads the fixed
     * `selected.apk` path and a caller must not be able to replace it while an app is starting.
     */
    fun read(context: Context, source: File): Result<SandboxApk> = runCatching {
        require(source.isFile) { "APK not found: ${source.path}" }
        require(source.length() in 1..MAX_BYTES) { "APK size is not supported: ${source.length()} bytes" }
        val target = target(context)
        if (source.canonicalFile == target.canonicalFile) {
            hardenReadOnly(target)
            return@runCatching metadata(context, target)
        }
        val temp = File(target.parentFile, "$FILE_NAME.tmp")
        source.inputStream().use { stream -> copy(stream, temp) }
        finish(temp, target)
        metadata(context, target)
    }

    private fun target(context: Context): File {
        val dir = File(context.cacheDir, "sandbox").apply { mkdirs() }
        return File(dir, FILE_NAME)
    }

    private fun copy(input: InputStream, temp: File) {
        var copied = 0L
        FileOutputStream(temp).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                copied += read
                require(copied <= MAX_BYTES) { "APK is larger than 1.5 GB" }
                output.write(buffer, 0, read)
            }
        }
        require(copied > 0) { "The selected file is empty" }
    }

    private fun finish(temp: File, target: File) {
        if (target.exists()) target.delete()
        require(temp.renameTo(target)) { "Could not store the APK preview" }
        hardenReadOnly(target)
    }

    /**
     * Android 14's Safer Dynamic Code Loading rejects a writable APK or dex: `PathClassLoader`
     * throws `SecurityException: Writable dex file ... is not allowed`. The APK is replaced on
     * every install, so making the completed copy strictly read-only is safe; deleting it later
     * only needs write permission on the parent directory. 0444 is applied with `chmod` as well as
     * `File.setWritable` because the latter is best-effort on some fused-storage providers.
     */
    fun hardenReadOnly(file: File): Boolean {
        runCatching {
            file.setWritable(false, false)
            Os.chmod(file.absolutePath, "444".toInt(8))
        }.onFailure {
            Log.w(TAG, "Could not make ${file.name} read-only; Android 14 may reject it", it)
        }
        return runCatching { !file.canWrite() }.getOrDefault(false)
    }

    private fun metadata(context: Context, target: File): SandboxApk {
        val info = packageInfo(context, target)
            ?: error("Not a readable APK")
        val application = info.applicationInfo ?: error("The APK has no application entry")
        // PackageManager reads the icon and label through sourceDir; point both at the copy.
        application.sourceDir = target.absolutePath
        application.publicSourceDir = target.absolutePath
        val label = runCatching { application.loadLabel(context.packageManager).toString() }
            .getOrDefault(info.packageName)
        return SandboxApk(
            path = target.absolutePath,
            packageName = info.packageName,
            label = label.ifBlank { info.packageName },
            versionName = info.versionName.orEmpty(),
            sizeBytes = target.length(),
            minSdk = application.minSdkVersion,
        )
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(context: Context, file: File): android.content.pm.PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.PackageInfoFlags.of(0L),
            )
        } else {
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }
}

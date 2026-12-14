package com.termfold.app.sandbox

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.os.Build
import android.system.Os
import android.util.Log
import android.view.ContextThemeWrapper
import dalvik.system.PathClassLoader
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/** The per-slot directories shared with the native path-redirect hooks. */
internal object SandboxGuestPaths {

    fun slotRoot(context: Context, slot: String, packageName: String): File =
        File(context.filesDir, "sandbox/$slot/$packageName")

    fun dataDir(context: Context, slot: String, packageName: String): File =
        File(slotRoot(context, slot, packageName), "data/user/0/$packageName")
}

/**
 * One guest APK prepared in a slot process.
 *
 * The class loader, guest Resources and guest Application are created once by
 * [SandboxVirtualization]. The stub Activity then instantiates the launcher Activity from
 * [launcherName] and hosts its decor view. Keeping the object here (instead of passing a Binder
 * across processes) is safe because the service and the stub Activity share the `:sandbox_pN`
 * process.
 */
class SandboxGuest(
    val context: Context,
    val slot: String,
    val packageName: String,
    val apkPath: String,
    val slotRoot: File,
    val dataDir: File,
    val loader: PathClassLoader,
    val resources: Resources,
    val assets: AssetManager,
    val applicationInfo: ApplicationInfo,
    val activityInfo: ActivityInfo,
    val launcherName: String,
    val nativeLibraryDir: File?,
) {
    lateinit var application: Application

    /** True once [application] has been constructed and attached to its guest base context. */
    val hasApplication: Boolean
        get() = ::application.isInitialized

    val filesDir: File = File(dataDir, "files").apply { mkdirs() }
    val cacheDir: File = File(dataDir, "cache").apply { mkdirs() }
    val noBackupDir: File = File(dataDir, "no_backup").apply { mkdirs() }
}

/**
 * A context whose resources, class loader and storage point at the guest APK and its slot tree.
 *
 * `ContextThemeWrapper` is used even for the guest Application: the wrapper supplies the guest
 * theme to `Activity.attach`, and overriding the storage getters keeps guest code from writing
 * into ShellForge's own `files/` and `cache/` directories.
 */
internal open class SandboxGuestContext(
    base: Context,
    protected val guest: SandboxGuest,
    themeResId: Int = 0,
) : ContextThemeWrapper(base, themeResId) {

    override fun getAssets(): AssetManager = guest.assets
    override fun getResources(): Resources = guest.resources
    override fun getClassLoader(): ClassLoader = guest.loader
    override fun getPackageName(): String = guest.packageName
    override fun getPackageCodePath(): String = guest.apkPath
    override fun getPackageResourcePath(): String = guest.apkPath
    override fun getApplicationInfo(): ApplicationInfo = guest.applicationInfo
    override fun getApplicationContext(): Context =
        if (guest.hasApplication) guest.application else this

    override fun getFilesDir(): File = guest.filesDir
    override fun getCacheDir(): File = guest.cacheDir
    override fun getNoBackupFilesDir(): File = guest.noBackupDir
    override fun getDataDir(): File = guest.dataDir
    override fun getDatabasePath(name: String): File =
        File(guest.dataDir, "databases/$name").apply { parentFile?.mkdirs() }

    override fun getDir(name: String, mode: Int): File =
        File(guest.dataDir, "app_$name").apply { mkdirs() }
}

/** The manifest facts needed to instantiate the guest's launcher Activity. */
class SandboxGuestManifest(
    val info: PackageInfo,
    val applicationInfo: ApplicationInfo,
    val activityInfo: ActivityInfo,
    val launcherName: String,
)

internal object SandboxGuestExtractor {

    private const val TAG = "SandboxGuest"
    private const val MAX_NATIVE_BYTES = 512L * 1024 * 1024

    /**
     * Extracts every `lib/arm64-v8a` shared object from the APK into the slot tree and returns
     * that directory. The directory becomes the `librarySearchPath` of the guest
     * `PathClassLoader`, which is what makes `System.loadLibrary` inside an app such as
     * com.akn.img2svg find its JNI libraries without installing the APK.
     */
    fun extractNativeLibraries(
        context: Context,
        slot: String,
        packageName: String,
        apkPath: String,
    ): File? {
        val libRoot = File(SandboxGuestPaths.slotRoot(context, slot, packageName), "lib")
        libRoot.deleteRecursively()
        val libDir = File(libRoot, "arm64-v8a")
        var extracted = 0
        var bytes = 0L
        runCatching {
            ZipFile(File(apkPath)).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory) continue
                    if (!entry.name.startsWith("lib/arm64-v8a/") || !entry.name.endsWith(".so")) {
                        continue
                    }
                    bytes += entry.size.coerceAtLeast(0)
                    if (bytes > MAX_NATIVE_BYTES) {
                        error("Guest native libraries exceed 512 MB")
                    }
                    val relative = entry.name.removePrefix("lib/arm64-v8a/")
                    val target = File(libDir, relative)
                    val canonicalRoot = libDir.canonicalFile
                    require(
                        target.canonicalPath.startsWith(canonicalRoot.path + File.separator),
                    ) { "Unsafe native library entry ${entry.name}" }
                    target.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                    extracted++
                }
            }
            if (extracted == 0) {
                libRoot.deleteRecursively()
                return null
            }
            // The loader needs execute permission, but guest code must not be able to replace a
            // library while it is mapped. 0555 is executable and strictly read-only.
            libDir.walkTopDown().filter { it.isFile }.forEach { library ->
                library.setWritable(false, false)
                library.setExecutable(true, false)
                Os.chmod(library.absolutePath, "555".toInt(8))
            }
            Log.i(TAG, "Extracted $extracted guest native libraries into ${libDir.path}")
            return libDir
        }.onFailure {
            Log.w(TAG, "Could not extract guest native libraries", it)
            libRoot.deleteRecursively()
        }
        return null
    }
}

internal object SandboxGuestManifests {

    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    fun resolve(
        context: Context,
        apkPath: String,
        assets: AssetManager,
        resources: Resources,
        nativeLibraryDir: File?,
        dataDir: File,
    ): SandboxGuestManifest {
        val info = packageInfo(context, apkPath) ?: error("PackageManager could not read the APK")
        val applicationInfo = info.applicationInfo ?: error("APK has no applicationInfo")
        applicationInfo.sourceDir = apkPath
        applicationInfo.publicSourceDir = apkPath
        applicationInfo.dataDir = dataDir.absolutePath
        applicationInfo.nativeLibraryDir = nativeLibraryDir?.absolutePath

        val activities = info.activities.orEmpty()
        val declared = findLauncher(assets, resources)
        val names = buildList {
            if (declared != null) add(declared)
            addAll(activities.map { it.name })
        }
        val launcher = declared
            ?: activities.firstOrNull { it.enabled }?.name
            ?: error("APK declares no launchable Activity")
        val qualified = qualify(info.packageName, launcher)
        val activityInfo = activities.firstOrNull { it.name == qualified || it.name == launcher }
            ?: activities.firstOrNull { it.enabled }
            ?: ActivityInfo().apply {
                name = qualified
                packageName = info.packageName
                this.applicationInfo = applicationInfo
                enabled = true
            }
        activityInfo.applicationInfo = applicationInfo
        return SandboxGuestManifest(info, applicationInfo, activityInfo, qualified)
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(context: Context, apkPath: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkPath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()),
            )
        } else {
            context.packageManager.getPackageArchiveInfo(apkPath, PackageManager.GET_ACTIVITIES)
        }

    /**
     * Reads the binary AndroidManifest and returns the enabled Activity behind
     * `MAIN`/`LAUNCHER`. `PackageInfo.activities` does not carry intent filters, so a tiny
     * XmlResourceParser pass is more reliable than guessing from the activity order.
     */
    private fun findLauncher(assets: AssetManager, resources: Resources): String? {
        var parser: XmlResourceParser? = null
        return try {
            parser = assets.openXmlResourceParser("AndroidManifest.xml")
            var activity: String? = null
            var aliasTarget: String? = null
            var enabled = true
            var insideFilter = false
            var hasMain = false
            var hasLauncher = false
            while (true) {
                when (parser.next()) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "activity", "activity-alias" -> {
                            activity = attr(parser, "name", resources)
                            aliasTarget = attr(parser, "targetActivity", resources)
                            enabled = attr(parser, "enabled", resources)?.toBooleanStrictOrNull() != false
                            insideFilter = false
                            hasMain = false
                            hasLauncher = false
                        }
                        "intent-filter" -> if (activity != null) {
                            insideFilter = true
                            hasMain = false
                            hasLauncher = false
                        }
                        "action" -> if (insideFilter &&
                            attr(parser, "name", resources) == "android.intent.action.MAIN"
                        ) {
                            hasMain = true
                        }
                        "category" -> if (insideFilter &&
                            attr(parser, "name", resources) == "android.intent.category.LAUNCHER"
                        ) {
                            hasLauncher = true
                        }
                    }
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "intent-filter" -> {
                            if (enabled && hasMain && hasLauncher && activity != null) {
                                return (aliasTarget ?: activity)
                            }
                            insideFilter = false
                        }
                        "activity", "activity-alias" -> {
                            activity = null
                            aliasTarget = null
                            insideFilter = false
                            hasMain = false
                            hasLauncher = false
                        }
                    }
                    XmlPullParser.END_DOCUMENT -> break
                }
            }
            null
        } catch (error: Throwable) {
            Log.w("SandboxGuest", "Could not inspect AndroidManifest.xml for a launcher", error)
            null
        } finally {
            parser?.close()
        }
    }

    private fun attr(parser: XmlResourceParser, name: String, resources: Resources): String? {
        val raw = parser.getAttributeValue(ANDROID_NS, name)
            ?: parser.getAttributeValue(null, name)
            ?: return null
        if (raw.startsWith("@")) {
            val id = parser.getAttributeResourceValue(ANDROID_NS, name, 0)
                .takeIf { it != 0 }
                ?: parser.getAttributeResourceValue(null, name, 0)
            if (id != 0) {
                return runCatching { resources.getString(id) }.getOrNull()
            }
        }
        return raw
    }

    private fun qualify(packageName: String, name: String): String = when {
        name.startsWith(".") -> packageName + name
        !name.contains('.') -> "$packageName.$name"
        else -> name
    }
}

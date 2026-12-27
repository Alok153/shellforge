import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

/*
 * Version numbers live in the repository-level version.properties, not in this file. Every release
 * build bumps PATCH and CODE exactly once and writes the values back, so two release APKs can never
 * share a version and the next build is already labelled. Debug builds keep the current numbers and
 * add -dev.<git commit count>, so the About screen never shows a meaningless duplicate build.
 */
val versionFile = rootProject.layout.projectDirectory.file("version.properties")
// providers.fileContents is configuration-cache aware: editing version.properties invalidates the
// cached configuration instead of leaving a stale version baked into the next build.
val versionText = providers.fileContents(versionFile).asText.getOrElse("")
val versionValues = Properties().apply {
    if (versionText.isNotBlank()) load(versionText.reader())
}
fun versionInt(key: String, fallback: Int): Int =
    versionValues.getProperty(key)?.trim()?.toIntOrNull() ?: fallback

val versionMajor = versionInt("VERSION_MAJOR", 2)
val versionMinor = versionInt("VERSION_MINOR", 5)
var versionPatch = versionInt("VERSION_PATCH", 0)
var versionCodeValue = versionInt("VERSION_CODE", 20)

// The NDK bundled in this checkout is the Android-host build: its clang targets
// /system/bin/linker64 and cannot execute inside the Debian/PRoot guest. When this flag is set in
// local.properties, CMake uses the NDK sysroot, prefab libraries and CRT with the host's native
// clang instead. Normal developer machines leave the flag unset and use the NDK toolchain as-is.
val hostClangFallback = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}.getProperty("shellforge.hostClangFallback")?.toBoolean() == true

val releaseTaskRequested = gradle.startParameter.taskNames.any { requested ->
    // Match tasks that actually produce or install a release APK/AAB (assembleRelease,
    // bundleRelease, installRelease...). Lint/test tasks must never consume a version number.
    val task = requested.substringAfterLast(':')
    Regex("^(assemble|bundle|install|package).*Release$").matches(task)
}
if (releaseTaskRequested) {
    // Allocate this build's version first, so the APK and Settings > About both report it, then
    // persist the next one. A failed build may still leave the file bumped; that is harmless and
    // safer than two successful releases sharing a version code.
    versionPatch += 1
    versionCodeValue += 1
    versionValues.setProperty("VERSION_MAJOR", versionMajor.toString())
    versionValues.setProperty("VERSION_MINOR", versionMinor.toString())
    versionValues.setProperty("VERSION_PATCH", versionPatch.toString())
    versionValues.setProperty("VERSION_CODE", versionCodeValue.toString())
    // Write a stable, human-readable file instead of Properties.store's dated comment, so a
    // release bump produces a one-line diff in git.
    versionFile.asFile.writeText(
        """
        # ShellForge version. This file is the single source of truth for the Android build.
        #
        # Release builds increment PATCH and CODE automatically and write the result back:
        #   ./gradlew :app:assembleRelease
        # Debug builds keep these numbers and append -dev.<git commit count>.
        VERSION_MAJOR=$versionMajor
        VERSION_MINOR=$versionMinor
        VERSION_PATCH=$versionPatch
        VERSION_CODE=$versionCodeValue
        """.trimIndent() + "\n",
    )
}
val baseVersionName = "$versionMajor.$versionMinor.$versionPatch"
// providers.exec is configuration-cache safe, unlike ProcessBuilder, and its result is stored in
// the cache entry as a build input.
val commitCount = providers.exec {
    commandLine("git", "rev-list", "--count", "HEAD")
    workingDir = rootDir
}.standardOutput.asText.map { it.trim().toIntOrNull() ?: 0 }.getOrElse(0)

android {
    namespace = "com.termfold.app"
    // 36 is the highest platform installed in this build environment (Android 16). Android 17
    // (API 37) is not available here, so it cannot be compiled against yet.
    compileSdk = 36

    defaultConfig {
        applicationId = "com.akn.shellforge"
        minSdk = 26
        // PRoot never calls execve on a program in app storage: its loader (a native library)
        // maps guest programs into memory itself, so the API 29+ rule does not affect the bundled
        // Linux environment. That was verified on a real Android 16 tablet; see
        // docs/ANDROID-COMPATIBILITY.md. Targeting 36 keeps the app installable on Android 17 and
        // removes the legacy-domain dependency, while the 14+ foreground-service and receiver
        // rules are handled below and in KeepAliveService.
        targetSdk = 36
        versionCode = versionCodeValue
        versionName = baseVersionName

        // The sandbox hook runtime is ARM64-only for now. Keeping the filter on the CMake build
        // (not on the app's packaging) leaves the Termux/PRoot libraries for other ABIs intact.
        externalNativeBuild {
            cmake {
                abiFilters += listOf("arm64-v8a")
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                if (hostClangFallback) {
                    // Appended last so it wins over AGP's NDK toolchain argument.
                    arguments += "-DCMAKE_TOOLCHAIN_FILE=" +
                        projectDir.resolve("src/main/cpp/host-clang.toolchain.cmake").absolutePath
                }
            }
        }
    }

    androidResources {
        localeFilters += listOf("en")
    }

    /**
     * Signing for the app.
     *
     * The key lives outside the project, in the `Sign_Key` folder shared by the AKN Android
     * projects. Its `keystore.properties` names the keystore relative to that folder. The same
     * configuration signs debug builds, so the APK in `dist/` is installable as a normal upgrade.
     * Without the folder the build still compiles (unsigned release, default debug key).
     */
    signingConfigs {
        create("release") {
            val keyDir = listOf(
                rootProject.file("Sign_Key"),
                rootProject.file("../Sign_Key"),
            ).firstOrNull { it.resolve("keystore.properties").isFile }

            val local = Properties()
            keyDir?.resolve("keystore.properties")?.inputStream()?.use { stream -> local.load(stream) }
            rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { stream -> local.load(stream) }

            fun secret(key: String, env: String): String? =
                local.getProperty(key) ?: System.getenv(env)

            // Never hard-code a key path or password in this file: they come from the ignored
            // keystore.properties / local.properties, or from the environment in CI.
            val configuredStore = local.getProperty("storeFile")
                ?: System.getenv("SHELLFORGE_KEYSTORE_FILE")
            val keystore = configuredStore
                ?.let { keyDir?.resolve(it) ?: rootProject.file(it) }
            val storePass = secret("storePassword", "SHELLFORGE_STORE_PASSWORD")
                ?: secret("termfold.storePassword", "TERMFOLD_STORE_PASSWORD")
            if (keystore != null && keystore.isFile && storePass != null) {
                storeFile = keystore
                storePassword = storePass
                keyAlias = local.getProperty("keyAlias")
                    ?: System.getenv("SHELLFORGE_KEY_ALIAS")
                    ?: "alok"
                keyPassword = local.getProperty("keyPassword")
                    ?: secret("termfold.keyPassword", "TERMFOLD_KEY_PASSWORD")
                    ?: storePass
                storeType = local.getProperty("storeType") ?: "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // 2.5.2-dev.42: the commit count makes test builds distinguishable while the release
            // version stays clean and reproducible.
            versionNameSuffix = "-dev.$commitCount"
            signingConfigs.getByName("release").takeIf { it.storeFile != null }?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.getByName("release").takeIf { it.storeFile != null }?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        // ByteHook ships as a prefab package with its header and libbytehook.so.
        prefab = true
    }

    ndkVersion = "30.0.16248370"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    // Output APKs carry the app's name rather than the module's: "ShellForge-release.apk" instead
    // of "app-release.apk".
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl)
                .outputFileName = "ShellForge-${name}.apk"
        }
    }

    // Bundled executables ship as lib*.so and are extracted so the OS places them in
    // nativeLibraryDir, the one location this app's SELinux domain may execute from.
    androidResources {
        // Executables must stay uncompressed so the loader can map them directly, and the Debian
        // image must stay byte-identical or its gzip stream is no longer valid. `.bin` is a
        // deliberately neutral extension: AGP transparently gunzips assets ending in `.gz`, which
        // would silently change the bytes this app ships.
        noCompress += listOf("so", "bin")
    }

    packaging {
        jniLibs {
            // Forces the native libraries to be extracted to disk at install time. With the
            // modern default (`extractNativeLibs=false`) they stay inside the APK and cannot be
            // exec'd, which breaks PRoot and its loader.
            useLegacyPackaging = true
            // The NDK bundled with this checkout is an Android-host build, so AGP's llvm-strip
            // cannot run under the Debian/PRoot guest. The libraries are already built stripped
            // (or, for the sandbox runtime, kept with symbols for native crash reports).
            keepDebugSymbols += "**/*.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")

    implementation("androidx.compose.ui:ui:1.10.3")
    implementation("androidx.compose.foundation:foundation:1.10.3")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.runtime:runtime:1.10.3")
    // Crisp Material glyphs for the extra-keys bar. R8 keeps only the referenced icons.
    implementation("androidx.compose.material:material-icons-extended:1.7.8")

    // ByteHook: PLT/GOT hook engine for the ARM64 sandbox runtime (MIT, prefab package).
    // 1.1.1 is the newest release whose AAR metadata does not require compileSdk 37, which this
    // build environment (and AGP 8.13) cannot use yet.
    implementation("com.bytedance:bytehook:1.1.1")

    // LSPosed HiddenApiBypass: official hidden-API exemption path used only inside the two
    // sandbox slot processes before the guest Activity is launched. 6.2 still supports the
    // Android 17 runtime where VMRuntime.setHiddenApiExemptions is no longer reachable.
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.2")

    // Google AI Edge LiteRT-LM: on-device .litertlm runtime for Local Models
    // (Apache-2.0). 0.21.0 ships 16 KB-aligned ARM64 JNI libraries and requires Kotlin 2.4
    // metadata support; it brings the GPU (MTP) and speculative-decoding APIs.
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")

    // Termux's terminal emulator + view, prebuilt with libtermux.so (native PTY) for every ABI.
    // The emulator renders the screen and the view handles gestures, keys and the IME; the native
    // side forks the PTY and execs whatever command it is handed, which is what makes the session
    // a real terminal rather than a pipe.
    implementation("com.github.termux.termux-app:terminal-emulator:0.118.3")
    implementation("com.github.termux.termux-app:terminal-view:0.118.3")

    implementation("androidx.datastore:datastore-preferences:1.1.7")

    // Room-backed Chat Mode history (threads, messages, search).
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.documentfile:documentfile:1.0.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")

    // The tar reader that unpacks the bundled rootfs is pure Kotlin with no Android
    // dependencies, so it is covered by a plain JVM test against the real Debian image.
    testImplementation("junit:junit:4.13.2")

    // Bzip2 decompression for registry agents that ship .tar.bz2 archives (goose). Only the
    // bzip2 decoder is used — tar and zip parsing stay in the app's own pure-Kotlin reader.
    implementation("org.apache.commons:commons-compress:1.25.0")

    // A real org.json for the JVM tests, whose classpath otherwise only has the Android
    // stubs that throw on every call.
    testImplementation("org.json:json:20240303")
}

tasks.withType<Test>().configureEach {
    // The rootfs image is a build input, not a fixture checked into source control, so the test
    // that reads it is pointed at the same file the app ships.
    systemProperty(
        "termfold.rootfsAsset",
        layout.projectDirectory.file("src/main/assets/debian-x86_64.bin").asFile.absolutePath,
    )
    // A local set of downloaded registry archives, when present, drives the AcpArchivesTest
    // against real agent downloads: -Dtermfold.acpArchives=<dir> on the gradle command line.
    System.getProperty("termfold.acpArchives")?.let {
        systemProperty("termfold.acpArchives", it)
    }
}

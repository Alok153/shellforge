package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the release-R8/native boundary: the JNI bridge class and method names must remain exact
 * and proguard-rules.pro must keep every reflective/JNI target plus the Sandbox and updater
 * components shipped in v2.9.1.
 */
class NativeBridgeContractTest {

    private fun proguardText(): String {
        val candidates = listOf(
            File("proguard-rules.pro"),
            File("app/proguard-rules.pro"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("proguard-rules.pro not found from ${File(".").absolutePath}")
    }

    private fun declaredNativeMethods(className: String): Set<String> {
        val type = Class.forName(className, false, javaClass.classLoader)
        return type.declaredMethods
            .filter { java.lang.reflect.Modifier.isNative(it.modifiers) }
            .map { it.name }
            .toSet()
    }

    @Test
    fun `LlamaBridge keeps its exact class name and JNI method set`() {
        val methods = declaredNativeMethods("com.termfold.app.llm.nativebridge.LlamaBridge")
        assertEquals(
            setOf(
                "nativeLoad",
                "nativeUnload",
                "nativeApplyChatTemplate",
                "nativeStart",
                "nativeNext",
                "nativeCancel",
                "nativeLastError",
                "nativeContextSize",
                "nativeBackendLabel",
                "nativeBackendNote",
                "nativeResolvedGpuLayers",
                "nativePromptTokens",
                "nativeGeneratedTokens",
                "nativePrefillSeconds",
                "nativeDecodeSeconds",
            ),
            methods,
        )
    }

    @Test
    fun `MnnBridge and SandboxHooks keep exact native entry points`() {
        assertEquals(
            setOf(
                "nativeLoad",
                "nativeUnload",
                "nativeStart",
                "nativeNext",
                "nativeCancel",
                "nativeIsRunning",
                "nativeLastError",
            ),
            declaredNativeMethods("com.termfold.app.llm.nativebridge.MnnBridge"),
        )
        assertEquals(
            setOf("nativeVersion", "nativeStart", "nativeScreenshot", "nativeInput"),
            declaredNativeMethods("com.termfold.app.sandbox.SandboxHooks"),
        )
    }

    @Test
    fun `proguard keeps local LLM JNI SDK and sandbox classes`() {
        val rules = proguardText()
        listOf(
            "-keep class com.termfold.app.llm.nativebridge.** { *; }",
            "-keep class com.akn.shellforge.llm.** { *; }",
            "-keep class com.google.ai.edge.litertlm.** { *; }",
            "-keep class com.alibaba.mnnllm.** { *; }",
            "-keep class com.termfold.app.llm.LocalLlmService { *; }",
            "-keepclasseswithmembernames class com.termfold.app.llm.nativebridge.**",
            "-keep class com.termfold.app.sandbox.SandboxHooks { *; }",
            "-keep class com.termfold.app.sandbox.SandboxSystemServiceHooks { *; }",
            "-keep class org.lsposed.hiddenapibypass.** { *; }",
            "-keep class com.termfold.app.MainActivity { *; }",
        ).forEach { rule ->
            assertTrue("Missing proguard rule: $rule", rules.contains(rule))
        }
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }
            .readText()
        assertTrue(manifest.contains(".crash.DebugCrashReceiver"))
    }

    @Test
    fun `manifest declares optional Adreno OpenCL native libraries inside application`() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }
            .readText()
        val appStart = manifest.indexOf("<application")
        val appEnd = manifest.indexOf("</application>")
        assertTrue("Manifest has an application element", appStart >= 0 && appEnd > appStart)
        val application = manifest.substring(appStart, appEnd)
        val tags = Regex("""<uses-native-library\b[^>]*>""").findAll(application)
            .map { it.value }
            .toList()
        listOf("libOpenCL.so", "libOpenCL-pixel.so", "libOpenCL_adreno.so", "libcdsprpc.so").forEach { lib ->
            assertTrue(
                "Missing optional uses-native-library for $lib inside <application>",
                tags.any { tag ->
                    tag.contains("android:name=\"$lib\"") &&
                        tag.contains("android:required=\"false\"")
                },
            )
        }
    }

    @Test
    fun `updater still points at the ShellForge repository and release version files exist`() {
        val updater = File("src/main/java/com/termfold/app/update/UpdateManager.kt")
            .takeIf { it.isFile }
            ?: File("app/src/main/java/com/termfold/app/update/UpdateManager.kt")
        assertNotNull(updater)
        assertTrue(updater.readText().contains("Alok153/shellforge"))

        val versionFile = listOf(File("version.properties"), File("../version.properties"))
            .firstOrNull { it.isFile }
        assertNotNull(versionFile)
        val version = versionFile!!.readText()
        assertTrue(version.contains("VERSION_MAJOR=2"))
        assertTrue(version.contains("VERSION_MINOR=9"))
    }
}

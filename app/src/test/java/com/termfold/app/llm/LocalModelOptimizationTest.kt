package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalModelOptimizationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun source(relative: String): String = listOf(
        File(relative),
        File("app/$relative"),
    ).first { it.isFile }.readText()

    private fun load(
        engine: EngineKind,
        mmprojPath: String? = null,
        backend: BackendPreference = BackendPreference.AUTO,
    ) = LoadConfig(
        modelPath = "/data/local/tmp/model.bin",
        modelId = "test-model",
        modelName = "Test Model",
        engine = engine,
        modelBytes = 1_000_000_000L,
        contextSize = 4096,
        threads = 4,
        backend = backend,
        mmprojPath = mmprojPath,
    )

    @Test
    fun `llama cpp mmproj is opt-in and skipped by default for fast text coding loads`() {
        val entry = LocalModelEntry(
            id = "qwen-local",
            name = "Qwen Local",
            engine = EngineKind.LLAMA_CPP,
            path = "/models/qwen-q4.gguf",
            sizeBytes = 2_000_000_000L,
            mmprojPath = "/models/mmproj-f16.gguf",
            supportsVision = true,
        )

        val defaultConfig = entry.toLoadConfig()
        assertNull("default llama.cpp load must skip mmproj (~644 MB saved)", defaultConfig.mmprojPath)
        assertTrue(defaultConfig.toJson().isNull("mmprojPath"))

        val optIn = entry.toLoadConfig(includeVision = true)
        assertEquals("/models/mmproj-f16.gguf", optIn.mmprojPath)

        val profile = EntryRuntimeProfiles.profile(entry, catalog = emptyList())
        assertTrue(profile.visionAvailable)
        assertFalse("opt-in mmproj defaults OFF", profile.defaultIncludeVision)
        val resolvedOff = EntryRuntimeProfiles.resolve(profile, null)
        assertFalse(resolvedOff.includeVision)
        assertNull(entry.toLoadConfig(includeVision = resolvedOff.includeVision).mmprojPath)
        val resolvedOn = EntryRuntimeProfiles.resolve(
            profile,
            ModelRuntimeSettings(includeVision = true),
        )
        assertTrue(resolvedOn.includeVision)
        assertEquals(
            "/models/mmproj-f16.gguf",
            entry.toLoadConfig(includeVision = resolvedOn.includeVision).mmprojPath,
        )

        // LiteRT text/vision checkboxes are strictly opt-in and default OFF for new models.
        val liteEntry = LocalModelEntry(
            id = "gemma-lite",
            name = "Gemma Lite",
            engine = EngineKind.LITERT_LM,
            path = "/models/gemma.litertlm",
            sizeBytes = 3_000_000_000L,
            supportsVision = true,
        )
        val liteProfile = EntryRuntimeProfiles.profile(liteEntry, catalog = emptyList())
        assertTrue(liteProfile.visionAvailable)
        assertFalse("LiteRT vision is opt-in and defaults OFF", liteProfile.defaultIncludeVision)
        val liteOff = liteEntry.toLoadConfig(includeVision = false)
        assertNull("vision off must never pass a LiteRT mmproj/builtin projector", liteOff.mmprojPath)
        val liteOn = liteEntry.toLoadConfig(includeVision = true)
        assertEquals("builtin", liteOn.mmprojPath)
    }

    @Test
    fun `runtime diagnostics report mmproj loaded or deferred with 644 MB saving`() {
        val deferred = LocalRuntimeDiagnostics.mmprojStatus(load(EngineKind.LLAMA_CPP))
        assertEquals(LocalRuntimeDiagnostics.MMPROJ_DEFERRED, deferred)
        assertEquals(644, LocalRuntimeDiagnostics.MMPROJ_SAVING_MB)
        assertTrue(deferred!!.contains("644 MB"))

        val loaded = LocalRuntimeDiagnostics.mmprojStatus(
            load(EngineKind.LLAMA_CPP, mmprojPath = "/models/mmproj-Q8_0.gguf"),
        )
        assertEquals("loaded (mmproj-Q8_0.gguf)", loaded)

        assertEquals(
            "loaded (builtin)",
            LocalRuntimeDiagnostics.mmprojStatus(
                load(EngineKind.LITERT_LM, mmprojPath = "builtin"),
            ),
        )
        assertEquals(
            "deferred (vision off)",
            LocalRuntimeDiagnostics.mmprojStatus(load(EngineKind.LITERT_LM)),
        )
        assertEquals("1.0 KB", LocalRuntimeDiagnostics.formatBytes(1024))
        assertEquals("1.5 MB", LocalRuntimeDiagnostics.formatBytes(1_572_864))
    }

    @Test
    fun `repack boosts threadsBatch only for the OpenCL weight load call`() {
        val gpu = load(EngineKind.LLAMA_CPP, backend = BackendPreference.GPU)
        assertEquals(6, LlamaCppBackend.nativeCall(gpu, "/lib").nThreadsBatch)
        assertEquals(
            "runtime contract must stay at 6 threadsBatch",
            LlamaConfigBuilder.DEFAULT_THREADS_BATCH,
            LlamaCppBackend.nativeCall(gpu, "/lib").nThreadsBatch,
        )
        assertEquals(12, LlamaCppBackend.repackCall(gpu, "/lib", availableProcessors = 12).nThreadsBatch)
        assertEquals(8, LlamaCppBackend.repackCall(gpu, "/lib", availableProcessors = 4).nThreadsBatch)
        assertEquals(16, LlamaCppBackend.repackCall(gpu, "/lib", availableProcessors = 64).nThreadsBatch)
        val cpu = load(EngineKind.LLAMA_CPP, backend = BackendPreference.CPU)
        assertEquals(6, LlamaCppBackend.repackCall(cpu, "/lib", availableProcessors = 12).nThreadsBatch)

        val backend = source("src/main/java/com/termfold/app/llm/LlamaCppBackend.kt")
        assertTrue(backend.contains("repackCall(config, nativeLibraryDir)"))
        assertTrue(backend.contains("LocalRuntimeDiagnostics.mmprojStatus(config)"))
        assertTrue(backend.contains("OpenClProgramCache.diagnosticLine()"))
        assertTrue(backend.contains("mmprojStatus = mmproj"))
        assertTrue(backend.contains("openClCache = cache"))
        assertTrue(backend.contains("mmprojStatus = (LocalRuntimeDiagnostics.mmprojStatus(cfg)"))
        assertTrue(backend.contains("openClCache = (OpenClProgramCache.diagnosticLine()"))
    }

    @Test
    fun `opencl cache exports TMPDIR and reports hit file count diagnostics`() {
        val dir = temp.newFolder("opencl_cache")
        File(dir, "kernel-a.bin").writeBytes(ByteArray(10))
        File(dir, "kernel-b.bin").writeBytes(ByteArray(30))
        val stats = OpenClProgramCache.stats(dir)
        assertEquals(2, stats.fileCount)
        assertEquals(40L, stats.totalBytes)
        assertTrue(stats.hit)
        assertTrue(stats.label.startsWith("hit · 2 files ·"))
        assertTrue(OpenClProgramCache.CACHE_ENV_KEYS.contains("TMPDIR"))
        assertTrue(OpenClProgramCache.CACHE_ENV_KEYS.contains("CL_CACHE_DIR"))
        assertTrue(OpenClProgramCache.CACHE_ENV_KEYS.contains("GGML_OPENCL_CACHE_DIR"))
        assertTrue(OpenClProgramCache.CACHE_ENV_KEYS.contains("XDG_CACHE_HOME"))

        val handler = source("src/main/java/com/termfold/app/llm/LocalOpenAiHandler.kt")
        assertTrue(handler.contains("\"mmproj_status\""))
        assertTrue(handler.contains("\"open_cl_cache\""))
        val lifecycle = source("src/main/java/com/termfold/app/llm/LocalLifecycle.kt")
        assertTrue(lifecycle.contains("mmproj_status"))
        assertTrue(lifecycle.contains("open_cl_cache"))
        assertTrue(lifecycle.contains("health.mmprojStatus"))
        assertTrue(lifecycle.contains("health.openClCache"))
        val screen = source("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt")
        assertTrue(screen.contains("status.mmprojStatus"))
        assertTrue(screen.contains("status.openClCache"))
        assertTrue(screen.contains("R.string.local_models_load_mmproj"))
        assertTrue(screen.contains("mmprojAvailable = profile.visionAvailable"))
        assertTrue(screen.contains("mmprojAvailable = visionAvailable"))
        val strings = source("src/main/res/values/strings.xml")
        assertTrue(strings.contains("Load vision projector (mmproj)"))
        assertTrue(strings.contains("644 MB"))
    }
}

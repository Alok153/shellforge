package com.termfold.app.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V2922ModelFixesTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private fun write(file: File, text: String = "x"): File {
        file.parentFile?.mkdirs()
        file.writeText(text)
        return file
    }

    @Test
    fun `shared LocalLlmState strips stale errors and maps live loaded and health to green Loaded`() {
        val stale = EngineStatus(
            phase = "loaded",
            engine = "LiteRT-LM",
            modelId = "gemma-4-e4b-litertlm",
            modelName = "Gemma 4 E4B",
            backend = "LiteRT-LM · GPU",
            contextSize = 16384,
            error = "prior load failure",
            errorDetails = "stale stack",
            serverError = "server failed",
            serverErrorDetails = "server stale detail",
            generationError = "old generation error",
            generationErrorDetails = "old detail",
        )
        val state = LocalLlmState(
            status = stale,
            localModeOn = true,
            serviceAlive = true,
        )
        assertEquals(LocalModelStatusVisual.RUNNING, state.visual)
        assertEquals("Loaded", state.statusLabel)
        assertNull(state.effectiveStatus.error)
        assertNull(state.effectiveStatus.errorDetails)
        assertNull(state.effectiveStatus.serverError)
        assertNull(state.effectiveStatus.serverErrorDetails)
        assertEquals("loaded", state.effectiveStatus.phase)

        // /health confirmation is authoritative even if the persisted status still carries error.
        val health = LocalLlmState(
            status = EngineStatus(
                phase = "error",
                modelId = "gemma-4-e4b-litertlm",
                error = "old error",
                errorDetails = "old details",
            ),
            localModeOn = true,
            serviceAlive = false,
            healthConfirmed = true,
        )
        assertEquals(LocalModelStatusVisual.RUNNING, health.visual)
        assertEquals("Loaded", health.statusLabel)
        assertNull(health.effectiveStatus.error)
        assertNull(health.effectiveStatus.errorDetails)
        assertEquals("loaded", health.effectiveStatus.phase)

        // Error / unexpected stop while local mode is ON stay red.
        val error = LocalLlmState(
            status = EngineStatus(phase = "error", error = "boom"),
            localModeOn = true,
            serviceAlive = true,
        )
        assertEquals(LocalModelStatusVisual.ERROR, error.visual)
        assertEquals("Error", error.statusLabel)

        val stopped = LocalLlmState(
            status = EngineStatus(
                phase = "stopped",
                error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
                userRequestedUnload = false,
            ),
            localModeOn = true,
            serviceAlive = false,
        )
        assertTrue(LocalModelStatusIndicator.isCrashStopped(stopped.status))
        assertEquals(LocalModelStatusVisual.ERROR, stopped.visual)
        assertEquals("Stopped", stopped.statusLabel)

        // Manual unload is gray Unloaded; local-mode OFF while loaded shows amber Loaded · CLI OFF.
        val manual = LocalLlmState(
            status = EngineStatus(phase = "stopped", userRequestedUnload = true),
            localModeOn = true,
            serviceAlive = false,
        )
        assertEquals(LocalModelStatusVisual.IDLE, manual.visual)
        assertEquals("Unloaded", manual.statusLabel)
        val off = state.copy(localModeOn = false)
        assertEquals(LocalModelStatusVisual.CLI_OFF, off.visual)
        assertEquals("Loaded · CLI OFF", off.statusLabel)
    }

    @Test
    fun `terminal quick sheet and active card share the same LocalLlmStateStore flow`() {
        fun source(relative: String): String = listOf(File(relative), File("app/$relative"))
            .first { it.isFile }
            .readText()

        val terminal = source("src/main/java/com/termfold/app/ui/screens/TerminalLocalModelStatus.kt")
        assertTrue(terminal.contains("LocalLlmStateStore.state.collectAsStateWithLifecycle()"))
        assertTrue(terminal.contains("LocalLlmStateStore.refresh(app)"))
        assertTrue(terminal.contains("sharedState.effectiveStatus"))
        val screen = source("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt")
        assertTrue(screen.contains("LocalLlmStateStore.state.collectAsStateWithLifecycle()"))
        assertTrue(screen.contains("sharedLlmState.effectiveStatus"))
    }

    @Test
    fun `mnn bundle validation reports exact missing and zero byte filenames`() {
        val empty = tempDir("mnn-empty")
        try {
            val validation = MnnBundleValidator.validate(empty)
            assertFalse(validation.valid)
            assertTrue(validation.missing.contains("config.json"))
            assertTrue(validation.missing.contains("llm_config.json"))
            assertTrue(validation.missing.contains("llm.mnn.weight"))
            assertTrue(validation.missing.contains("tokenizer.txt"))
            val summary = validation.summary
            assertTrue(summary.contains("config.json"))
            assertTrue(summary.contains("llm_config.json"))
            assertTrue(summary.contains("llm.mnn.weight"))
            assertTrue(summary.contains("tokenizer.txt"))
        } finally {
            empty.deleteRecursively()
        }

        val zero = tempDir("mnn-zero")
        try {
            write(File(zero, "config.json"), "")
            write(File(zero, "llm_config.json"), "")
            val validation = MnnBundleValidator.validate(zero)
            assertFalse(validation.valid)
            assertTrue(validation.zeroByte.contains("config.json"))
            assertTrue(validation.zeroByte.contains("llm_config.json"))
            assertTrue(validation.summary.contains("Zero-byte"))
            assertTrue(validation.summary.contains("config.json"))
            assertTrue(validation.summary.contains("llm_config.json"))
        } finally {
            zero.deleteRecursively()
        }
    }

    @Test
    fun `mnn bundle honors declared filenames and alternative extensions`() {
        val declared = tempDir("mnn-declared")
        try {
            write(
                File(declared, "config.json"),
                JSONObject()
                    .put("llm_model", "custom.mnn")
                    .put("llm_weight", "custom.weight")
                    .put("tokenizer_file", "tokenizer.mtok")
                    .toString(),
            )
            write(File(declared, "llm_config.json"), "{}")
            write(File(declared, "custom.mnn"), "mnn")
            write(File(declared, "custom.weight"), "weights")
            write(File(declared, "tokenizer.mtok"), "tok")
            val validation = MnnBundleValidator.validate(declared)
            assertTrue(validation.summary, validation.valid)
            assertEquals("custom.mnn", validation.modelFile?.name)
            assertEquals("custom.weight", validation.weightFile?.name)
            assertEquals("tokenizer.mtok", validation.tokenizerFile?.name)

            // A declared missing weight must not silently fall back to another .weight file.
            File(declared, "custom.weight").delete()
            write(File(declared, "llm.mnn.weight"), "fallback")
            val missing = MnnBundleValidator.validate(declared)
            assertFalse(missing.valid)
            assertTrue(missing.missing.contains("custom.weight"))
        } finally {
            declared.deleteRecursively()
        }

        val auto = tempDir("mnn-auto")
        try {
            write(File(auto, "config.json"), "{}")
            write(File(auto, "llm_config.json"), "{}")
            write(File(auto, "model-q4.mnn"), "mnn")
            write(File(auto, "model-q4.mnn.weight"), "weights")
            write(File(auto, "tokenizer.mtok"), "tok")
            val validation = MnnBundleValidator.validate(auto)
            assertTrue(validation.summary, validation.valid)
            assertEquals("model-q4.mnn", validation.modelFile?.name)
            assertEquals("model-q4.mnn.weight", validation.weightFile?.name)
            assertEquals("tokenizer.mtok", validation.tokenizerFile?.name)
        } finally {
            auto.deleteRecursively()
        }
    }

    @Test
    fun `mnn runtime config uses app private absolute paths tmp_path and clamped limits`() {
        val dir = tempDir("mnn-runtime")
        try {
            val modelDir = File(dir, "model").apply { mkdirs() }
            write(File(modelDir, "config.json"), "{}")
            write(File(modelDir, "llm_config.json"), "{}")
            write(File(modelDir, "llm.mnn"), "mnn")
            write(File(modelDir, "llm.mnn.weight"), "weights")
            write(File(modelDir, "tokenizer.txt"), "tok")
            val validation = MnnBundleValidator.validate(modelDir)
            assertTrue(validation.valid)

            val cache = File(dir, "cache")
            val runtimeDir = File(cache, "mnn_runtime/model-x")
            val tmpDir = File(cache, "mnn_tmp")
            val config = LoadConfig(
                modelPath = modelDir.absolutePath,
                modelId = "model-x",
                engine = EngineKind.MNN,
                contextSize = 100_000,
                threads = 32,
                backend = BackendPreference.GPU,
                precision = "high",
                useMmap = false,
            )
            val json = MnnConfigBuilder.buildRuntime(
                config = config,
                baseConfigJson = """
                    {
                      "temperature": 0.2,
                      "custom_key": "keep",
                      "llm_model": "llm.mnn",
                      "llm_weight": "llm.mnn.weight",
                      "llm_config": "llm_config.json",
                      "tokenizer_file": "tokenizer.txt",
                      "max_all_tokens": 2048,
                      "max_new_tokens": 1024,
                      "thread_num": 4,
                      "runtime_dir": "/stale/runtime"
                    }
                """.trimIndent(),
                validation = validation,
                runtimeDir = runtimeDir,
                tmpDir = tmpDir,
            )
            // Original config fields are preserved verbatim; only the four runtime fields change.
            assertEquals("llm.mnn", json.getString("llm_model"))
            assertEquals("llm.mnn.weight", json.getString("llm_weight"))
            assertEquals("llm_config.json", json.getString("llm_config"))
            assertEquals("tokenizer.txt", json.getString("tokenizer_file"))
            assertEquals(0.2, json.getDouble("temperature"), 0.0001)
            assertEquals("keep", json.getString("custom_key"))
            assertEquals(2048, json.getInt("max_all_tokens"))
            assertEquals(1024, json.getInt("max_new_tokens"))
            assertEquals(4, json.getInt("thread_num"))
            assertEquals("/stale/runtime", json.getString("runtime_dir"))
            assertEquals(tmpDir.absolutePath, json.getString("tmp_path"))
            assertTrue(json.getString("tmp_path").contains("mnn_tmp"))
            assertEquals("opencl", json.getString("backend_type"))
            assertEquals("high", json.getString("precision"))
            assertFalse(json.getBoolean("use_mmap"))

            // CPU fallback writes CPU backend_type; with no base all other keys stay absent.
            val cpu = MnnConfigBuilder.buildRuntime(
                config.copy(backend = BackendPreference.CPU, contextSize = 128),
                null,
                validation,
                runtimeDir,
                tmpDir,
            )
            assertEquals("cpu", cpu.getString("backend_type"))
            assertFalse(cpu.has("max_all_tokens"))
            assertFalse(cpu.has("llm_model"))
            assertEquals(File(runtimeDir, "config.json").absolutePath, MnnConfigBuilder.runtimeConfigFile(runtimeDir).absolutePath)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `mnn diagnostics include directory listing files sizes and runtime config`() {
        val dir = tempDir("mnn-diag")
        try {
            val modelDir = File(dir, "model").apply { mkdirs() }
            write(File(modelDir, "config.json"), "{}")
            write(File(modelDir, "llm.mnn"), "model-data")
            val runtimeDir = File(dir, "runtime").apply { mkdirs() }
            write(File(runtimeDir, "config.json"), """{"llm_model":"/abs/model"}""")
            val listing = MnnDiagnostics.directoryListing(modelDir)
            assertTrue(listing.contains("config.json (2 bytes)"))
            assertTrue(listing.contains("llm.mnn (10 bytes)"))
            val details = MnnDiagnostics.failureDetails(
                modelDir = modelDir,
                runtimeDir = runtimeDir,
                reason = "MNN load returned 0",
                generatedConfig = """{"generated":true}""",
                includeLogcat = false,
                pid = 0,
            )
            assertTrue(details.contains("Reason: MNN load returned 0"))
            assertTrue(details.contains("Directory listing:"))
            assertTrue(details.contains("llm.mnn (10 bytes)"))
            assertTrue(details.contains("Runtime directory:"))
            assertTrue(details.contains("/abs/model"))
            assertTrue(details.contains("Generated config:"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `per model tune settings stay isolated by canonical model key`() {
        val variantA = LocalModelVariant("q4", "Q4", emptyList())
        val variantB = LocalModelVariant("q8", "Q8", emptyList())
        val cardA = LocalModelCatalogEntry(
            id = "model-a",
            name = "Model A",
            family = "qwen",
            engine = EngineKind.LLAMA_CPP,
            summary = "A",
            variants = listOf(variantA),
            license = "Apache-2.0",
            sourceUrl = "https://example.com/a",
            defaultBackend = BackendPreference.GPU,
            defaultContext = 8192,
        )
        val cardB = LocalModelCatalogEntry(
            id = "model-b",
            name = "Model B",
            family = "gemma",
            engine = EngineKind.LITERT_LM,
            summary = "B",
            variants = listOf(variantB),
            license = "Apache-2.0",
            sourceUrl = "https://example.com/b",
            defaultContext = 4096,
        )
        val entryA = LocalModelEntry(
            id = "entry-a",
            name = "Model A",
            engine = EngineKind.LLAMA_CPP,
            path = "/models/a.gguf",
            sizeBytes = 1_000,
            source = "imported",
            curatedId = "model-a",
            variantId = "q4",
        )
        val entryA2 = entryA.copy(id = "entry-a-imported", path = "/imported/model-a.gguf", curatedId = null, variantId = null)
        val catalog = listOf(cardA, cardB)
        val keyA = RuntimeSettingsKeys.forCatalog(cardA, variantA)
        val keyA2 = RuntimeSettingsKeys.forEntry(entryA2, catalog)
        val keyB = RuntimeSettingsKeys.forCatalog(cardB, variantB)
        assertEquals(keyA, keyA2)
        assertNotEquals(keyA, keyB)

        val profileA = EntryRuntimeProfiles.profile(entryA, catalog, totalRamBytes = 12L * 1024 * 1024 * 1024)
        val profileB = EntryRuntimeProfiles.profile(
            LocalModelEntry(
                id = "entry-b",
                name = "Model B",
                engine = EngineKind.LITERT_LM,
                path = "/models/b.litertlm",
                sizeBytes = 2_000,
                source = "imported",
                curatedId = "model-b",
                variantId = "q8",
            ),
            catalog,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
        )
        assertEquals(keyA, profileA.key)
        assertEquals(keyB, profileB.key)

        val dir = tempDir("tune-store")
        try {
            val store = RuntimeSettingsStore(File(dir, "runtime_settings.json"))
            store.put(
                profileA.key,
                ModelRuntimeSettings(
                    hardwareMode = BackendPreference.GPU,
                    contextSize = 16384,
                    precision = "high",
                    thinkingMode = true,
                    includeVision = true,
                ),
            )
            store.put(
                profileB.key,
                ModelRuntimeSettings(
                    hardwareMode = BackendPreference.CPU,
                    contextSize = 4096,
                    precision = "low",
                ),
            )
            val loaded = store.load()
            assertEquals(16384, loaded[profileA.key]?.contextSize)
            assertEquals(BackendPreference.GPU, loaded[profileA.key]?.hardwareMode)
            assertEquals("high", loaded[profileA.key]?.precision)
            assertTrue(loaded[profileA.key]?.thinkingMode == true)
            assertTrue(loaded[profileA.key]?.includeVision == true)
            assertEquals(4096, loaded[profileB.key]?.contextSize)
            assertEquals(BackendPreference.CPU, loaded[profileB.key]?.hardwareMode)
            assertEquals("low", loaded[profileB.key]?.precision)
            assertNull(loaded[profileB.key]?.thinkingMode)

            // Updating Model A only replaces its own canonical entry; Model B is untouched.
            store.put(profileA.key, ModelRuntimeSettings(contextSize = 8192))
            val after = store.load()
            assertEquals(8192, after[profileA.key]?.contextSize)
            assertNull(after[profileA.key]?.precision)
            assertEquals(4096, after[profileB.key]?.contextSize)
            assertEquals("low", after[profileB.key]?.precision)
            assertEquals(2, after.size)
        } finally {
            dir.deleteRecursively()
        }

        fun source(relative: String): String = listOf(File(relative), File("app/$relative"))
            .first { it.isFile }
            .readText()
        val screen = source("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt")
        assertTrue(screen.contains("rememberSaveable(profile.key)"))
        assertTrue(screen.contains("rememberSaveable(group.key)"))
        assertTrue(screen.contains("runtimeSettings[profile.key]"))
    }

    @Test
    fun `decode rate meter uses strictly first to last token timestamps`() {
        val meter = DecodeRateMeter()
        meter.reset()
        // Prefill gap before first token must not affect decode rate.
        var rate = meter.onToken(5_000_000_000L)
        assertEquals(0.0, rate, 0.0001)
        rate = meter.onToken(6_000_000_000L)
        assertEquals(1.0, rate, 0.0001)
        rate = meter.onToken(7_000_000_000L)
        assertEquals(1.0, rate, 0.0001) // (3-1) tokens / 2 s
        assertEquals(3L, meter.tokenCount)
        assertEquals(5_000_000_000L, meter.firstTokenNs)
        assertEquals(7_000_000_000L, meter.lastTokenNs)
        assertEquals(2.0, meter.decodeSeconds, 0.0001)
        assertEquals(1.0, meter.decodeTokensPerSec, 0.0001)

        // Idle time after the last token and a later snapshot change nothing.
        assertEquals(1.0, meter.decodeTokensPerSec, 0.0001)
        meter.reset()
        assertEquals(0.0, meter.decodeTokensPerSec, 0.0001)
    }
}

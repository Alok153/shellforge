package com.termfold.app.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure JVM coverage for the local-model lifecycle: live `/health` parsing, reconciliation of
 * stale stopped/error/LMKD state, kill-detection rules and backend reason resolution.
 */
class LocalLifecycleTest {

    private val loadedHealth = LiveHealth(
        loaded = true,
        phase = "loaded",
        engine = "llama.cpp",
        modelId = "qwen3.5-4b-gguf-q4_k_m",
        modelName = "Qwen3.5 4B GGUF + mmproj · Q4_K_M",
        backend = "GPU (OpenCL)",
        backendNote = "Adreno 830",
        backendReason = BackendReason.ADRENO_OPENCL_ACTIVE,
        contextSize = 8192,
        modelBytes = 2_740_937_888L,
        rssMb = 4779.0625,
        availableRamMb = 3200L,
        tokensPerSec = 21.5,
        prefillTokensPerSec = 88.0,
        decodeTokensPerSec = 21.5,
    )

    @Test
    fun `live health JSON parses loaded model rss and backend reason`() {
        val json = JSONObject()
            .put("status", "ok")
            .put("phase", "loaded")
            .put("loaded", true)
            .put("engine", "llama.cpp")
            .put("model", "Qwen3.5 4B GGUF + mmproj · Q4_K_M")
            .put("model_id", "qwen3.5-4b-gguf-q4_k_m")
            .put("context_size", 8192)
            .put("model_bytes", 2_740_937_888L)
            .put("tokens_per_sec", 21.5)
            .put("prefill_tokens_per_sec", 88.0)
            .put("decode_tokens_per_sec", 21.5)
            .put("rss_mb", PreflightGuard.rssKiBToMb(4_893_760L))
            .put("available_ram_mb", 3200L)
            .put("backend", "GPU (OpenCL)")
            .put("backend_note", "Adreno 830")
            .put("backend_reason", BackendReason.ADRENO_OPENCL_ACTIVE)
            .put("user_requested_unload", false)
            .put("error", JSONObject.NULL)
        val parsed = LocalHealthProbe.parse(json)
        assertNotNull(parsed)
        val health = parsed ?: error("Missing parsed health")
        assertTrue(health.loaded)
        assertEquals("loaded", health.phase)
        assertEquals("llama.cpp", health.engine)
        assertEquals("qwen3.5-4b-gguf-q4_k_m", health.modelId)
        assertEquals("Qwen3.5 4B GGUF + mmproj · Q4_K_M", health.modelName)
        assertEquals("GPU (OpenCL)", health.backend)
        assertEquals("Adreno 830", health.backendNote)
        assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, health.backendReason)
        assertFalse(health.userRequestedUnload)
        assertEquals(8192, health.contextSize)
        assertEquals(2_740_937_888L, health.modelBytes)
        assertEquals(4779.0625, health.rssMb, 0.0001)
        assertEquals(3200L, health.availableRamMb ?: -1L)
        assertEquals(21.5, health.tokensPerSec, 0.0001)
        assertEquals(88.0, health.prefillTokensPerSec, 0.0001)
        assertNull(health.error)

        // JSON string / minimal shapes.
        val minimal = LocalHealthProbe.parse("""{"loaded":true,"phase":"loaded"}""")
        assertNotNull(minimal)
        val minimalHealth = minimal ?: error("Missing minimal health")
        assertTrue(minimalHealth.loaded)
        assertEquals("loaded", minimalHealth.phase)
        val stopped = LocalHealthProbe.parse("""{"loaded":false,"phase":"stopped"}""")
        assertNotNull(stopped)
        val stoppedHealth = stopped ?: error("Missing stopped health")
        assertFalse(stoppedHealth.loaded)
        assertEquals("stopped", stoppedHealth.phase)

        // Missing markers or invalid JSON are not health snapshots.
        assertNull(LocalHealthProbe.parse("{}"))
        assertNull(LocalHealthProbe.parse("not json"))
    }

    @Test
    fun `system info and exact OpenCL diagnostics survive parsing reconciliation and status json`() {
        val systemInfo = "CPU : ARMv8.2 = 1 | OpenCL : Adreno (TM) 830 = 1 | CPU features: fp16 dotprod i8mm"
        val activeReason = "Adreno 830 OpenCL active · n_gpu_layers=99 · f16 KV"
        val json = JSONObject()
            .put("loaded", true)
            .put("phase", "loaded")
            .put("engine", "llama.cpp")
            .put("backend", "GPU (OpenCL)")
            .put("backend_note", "OpenCL GPU: Adreno (TM) 830")
            .put("backend_reason", activeReason)
            .put("system_info", systemInfo)
        val health = LocalHealthProbe.parse(json)
        assertNotNull(health)
        assertEquals(activeReason, health!!.backendReason)
        assertEquals(systemInfo, health.systemInfo)

        val stale = EngineStatus(phase = "stopped", backend = "CPU", updatedAt = 10L)
        val reconciled = LocalStatusReconciler.reconcile(stale, health, now = 20L)
        assertEquals("GPU (OpenCL)", reconciled.backend)
        assertEquals("OpenCL GPU: Adreno (TM) 830", reconciled.backendNote)
        assertEquals(activeReason, reconciled.backendReason)
        assertEquals(activeReason, reconciled.resolvedBackendReason())
        assertEquals(systemInfo, reconciled.systemInfo)
        assertEquals(20L, reconciled.updatedAt)

        val roundtrip = EngineStatus.fromJson(JSONObject(reconciled.toJson().toString()))
        assertEquals(activeReason, roundtrip.backendReason)
        assertEquals(systemInfo, roundtrip.systemInfo)
        assertEquals(reconciled.sanitized(), roundtrip.sanitized())

        // Exact native probe failures are preserved verbatim, including multi-line details.
        val failures = listOf(
            "libOpenCL.so: dlopen failed: library \"libOpenCL.so\" not found",
            "libOpenCL_adreno.so: dlopen failed: library \"libOpenCL_adreno.so\" not found",
            "/vendor/lib64/libOpenCL.so: dlopen failed: cannot locate symbol \"clGetPlatformIDs\"",
            "libOpenCL.so: clGetPlatformIDs failed: CL_PLATFORM_NOT_FOUND_KHR (-1001)",
            "OpenCL not compiled in",
        )
        for (reason in failures) {
            val fallback = EngineStatus(
                phase = "loaded",
                backend = "CPU",
                backendReason = reason,
                systemInfo = null,
            )
            val parsed = EngineStatus.fromJson(JSONObject(fallback.toJson().toString()))
            assertEquals(reason, parsed.backendReason)
            assertEquals(reason, parsed.resolvedBackendReason())
            assertNull(parsed.systemInfo)
            assertEquals(reason, parsed.sanitized().backendReason)
        }

        // Loading health updates system info without regressing loaded-only diagnostics.
        val loading = LiveHealth(loaded = false, phase = "loading", systemInfo = systemInfo)
        val stillLoading = LocalStatusReconciler.reconcile(stale, loading, now = 30L)
        assertEquals("loading", stillLoading.phase)
        assertEquals(systemInfo, stillLoading.systemInfo)
    }

    @Test
    fun `stale stopped and error state reconciles to loaded from live health`() {
        val stale = EngineStatus(
            phase = "stopped",
            engine = "llama.cpp",
            modelId = "old-model",
            backend = "CPU",
            rssMb = 0.0,
            error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
            errorDetails = "stale crash details",
            serverError = "Could not start the localhost server.",
            serverErrorDetails = "bind failed",
            updatedAt = 100L,
        )
        val reconciled = LocalStatusReconciler.reconcile(stale, loadedHealth, now = 200L)
        assertEquals("loaded", reconciled.phase)
        assertTrue(reconciled.isLoaded)
        assertEquals("llama.cpp", reconciled.engine)
        assertEquals("qwen3.5-4b-gguf-q4_k_m", reconciled.modelId)
        assertEquals("Qwen3.5 4B GGUF + mmproj · Q4_K_M", reconciled.modelName)
        assertEquals("GPU (OpenCL)", reconciled.backend)
        assertEquals("Adreno 830", reconciled.backendNote)
        assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, reconciled.backendReason)
        assertEquals(8192, reconciled.contextSize)
        assertEquals(2_740_937_888L, reconciled.modelBytes)
        assertEquals(4779.0625, reconciled.rssMb, 0.0001)
        assertEquals(3200L, reconciled.availableRamMb ?: -1L)
        assertEquals(21.5, reconciled.tokensPerSec, 0.0001)
        assertEquals(88.0, reconciled.prefillTokensPerSec, 0.0001)
        assertEquals(21.5, reconciled.decodeTokensPerSec, 0.0001)
        assertNull(reconciled.error)
        assertNull(reconciled.errorDetails)
        assertNull(reconciled.serverError)
        assertNull(reconciled.serverErrorDetails)
        assertEquals(200L, reconciled.updatedAt)
        assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, reconciled.resolvedBackendReason())

        // Stale load errors from an error phase are cleared too.
        val staleError = stale.copy(
            phase = "error",
            error = "Could not load Qwen3.5-4B. ${LocalLlmErrors.NATIVE_LOAD_REASON}",
            errorDetails = "Native stderr: failed to load",
        )
        val reconciledError = LocalStatusReconciler.reconcile(staleError, loadedHealth, now = 250L)
        assertEquals("loaded", reconciledError.phase)
        assertNull(reconciledError.error)
        assertNull(reconciledError.errorDetails)
        assertEquals(250L, reconciledError.updatedAt)
    }

    @Test
    fun `loading health clears stale errors and keeps loading phase`() {
        val stale = EngineStatus(
            phase = "stopped",
            engine = "llama.cpp",
            modelId = "old-model",
            error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
            errorDetails = "killed",
            serverError = "server error",
            serverErrorDetails = "details",
            updatedAt = 10L,
        )
        val loadingHealth = LiveHealth(
            loaded = false,
            phase = "loading",
            engine = "llama.cpp",
            modelId = "qwen3.5-4b-gguf-q4_k_m",
            modelName = "Qwen3.5 4B GGUF + mmproj · Q4_K_M",
        )
        val reconciled = LocalStatusReconciler.reconcile(stale, loadingHealth, now = 20L)
        assertEquals("loading", reconciled.phase)
        assertEquals("qwen3.5-4b-gguf-q4_k_m", reconciled.modelId)
        assertEquals("Qwen3.5 4B GGUF + mmproj · Q4_K_M", reconciled.modelName)
        assertNull(reconciled.error)
        assertNull(reconciled.errorDetails)
        assertNull(reconciled.serverError)
        assertNull(reconciled.serverErrorDetails)
        assertEquals(20L, reconciled.updatedAt)
    }

    @Test
    fun `idle or unavailable live health leaves state untouched`() {
        val stale = EngineStatus(
            phase = "stopped",
            modelId = "old",
            error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
            updatedAt = 10L,
        )
        assertEquals(stale, LocalStatusReconciler.reconcile(stale, null))
        val idle = LiveHealth(loaded = false, phase = "stopped")
        assertEquals(stale, LocalStatusReconciler.reconcile(stale, idle, now = 20L))
    }

    @Test
    fun `kill detection never fires while loading or when live health says loaded`() {
        assertFalse(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "loading",
                markerPresent = false,
                pidAlive = false,
                healthLoaded = false,
            ),
        )
        assertFalse(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "loaded",
                markerPresent = false,
                pidAlive = false,
                healthLoaded = true,
            ),
        )
        assertFalse(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "loaded",
                markerPresent = true,
                pidAlive = true,
                healthLoaded = false,
            ),
        )
        assertTrue(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "loaded",
                markerPresent = false,
                pidAlive = false,
                healthLoaded = false,
            ),
        )
        assertTrue(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "loaded",
                markerPresent = true,
                pidAlive = false,
                healthLoaded = false,
            ),
        )
        assertFalse(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "stopped",
                markerPresent = false,
                pidAlive = false,
                healthLoaded = false,
            ),
        )
    }

    @Test
    fun `stopped notification is cancelled while loading or running`() {
        assertTrue(LocalLifecycleRules.shouldCancelStoppedNotification("loading"))
        assertTrue(LocalLifecycleRules.shouldCancelStoppedNotification("loaded"))
        assertFalse(LocalLifecycleRules.shouldCancelStoppedNotification("stopped"))
        assertFalse(LocalLifecycleRules.shouldCancelStoppedNotification("error"))
        assertFalse(LocalLifecycleRules.shouldCancelStoppedNotification("idle"))
        assertTrue(LocalLifecycleRules.isRunning(EngineStatus(phase = "loaded")))
        assertFalse(LocalLifecycleRules.isRunning(EngineStatus(phase = "stopped")))
        assertFalse(LocalLifecycleRules.isRunning(EngineStatus()))
    }

    @Test
    fun `backend reason reports Adreno OpenCL or the exact CPU fallback`() {
        assertEquals(
            BackendReason.ADRENO_OPENCL_ACTIVE,
            BackendReason.from(EngineKind.LLAMA_CPP, "GPU (OpenCL)", "Adreno 830", BackendPreference.AUTO),
        )
        assertEquals(
            BackendReason.OPENCL_ACTIVE,
            BackendReason.from(EngineKind.LLAMA_CPP, "GPU (OpenCL)", null, BackendPreference.GPU),
        )
        val fallback = "OpenCL init failed; CPU (SIMD) fallback active"
        assertEquals(
            fallback,
            BackendReason.from(EngineKind.LLAMA_CPP, "CPU (SIMD)", fallback, BackendPreference.AUTO),
        )
        assertEquals(
            "OpenCL GPU unavailable (CPU fallback)",
            BackendReason.from(
                EngineKind.LLAMA_CPP,
                "GPU (OpenCL)",
                "OpenCL GPU unavailable (CPU fallback)",
                BackendPreference.AUTO,
            ),
        )
        assertEquals(
            "CPU only selected",
            BackendReason.from(EngineKind.LLAMA_CPP, "CPU (SIMD)", null, BackendPreference.CPU),
        )
        assertEquals(
            "LiteRT GPU active",
            BackendReason.from(EngineKind.LITERT_LM, "LiteRT GPU", null, BackendPreference.GPU),
        )
        assertNull(BackendReason.from(EngineKind.LLAMA_CPP, "CPU (SIMD)", null, BackendPreference.AUTO))

        // EngineStatus serializes backendReason and falls back for older status files.
        val status = EngineStatus(
            phase = "loaded",
            backend = "GPU (OpenCL)",
            backendNote = "Adreno 830",
            backendReason = BackendReason.ADRENO_OPENCL_ACTIVE,
        )
        val restored = EngineStatus.fromJson(JSONObject(status.toJson().toString()))
        assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, restored.backendReason)
        assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, restored.resolvedBackendReason())

        val legacy = EngineStatus(phase = "loaded", backend = "GPU (OpenCL)", backendNote = "Adreno 830")
        assertNull(legacy.backendReason)
        assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, legacy.resolvedBackendReason())

        val legacyCpu = EngineStatus(phase = "loaded", backend = "CPU (SIMD)", backendNote = fallback)
        assertEquals(fallback, legacyCpu.resolvedBackendReason())
    }

    @Test
    fun `manual unload is sticky and never reports a false LMKD kill`() {
        val loaded = EngineStatus(
            phase = "loaded",
            engine = "llama.cpp",
            modelId = "qwen3.5-4b",
            modelName = "Qwen3.5 4B",
            modelPath = "/models/qwen3.5-4b.gguf",
            backend = "GPU (OpenCL)",
            backendNote = "Adreno 830",
            backendReason = BackendReason.ADRENO_OPENCL_ACTIVE,
            systemInfo = "CPU : ARMv8.2 = 1 | OpenCL : Adreno (TM) 830 = 1",
            contextSize = 4096,
            modelBytes = 2_740_937_888L,
            tokensPerSec = 21.5,
            rssMb = 2867.2,
            error = "stale error",
            errorDetails = "stale details",
            updatedAt = 10L,
        )
        val manual = loaded.asManualUnloadStopped(now = 20L)
        assertEquals("stopped", manual.phase)
        assertFalse(manual.isLoaded)
        assertTrue(manual.userRequestedUnload)
        assertNull(manual.modelId)
        assertNull(manual.modelName)
        assertNull(manual.backend)
        assertNull(manual.backendReason)
        assertNull(manual.backendNote)
        assertNull(manual.systemInfo)
        assertNull(manual.error)
        assertNull(manual.errorDetails)
        assertNull(manual.serverError)
        assertEquals(0, manual.contextSize)
        assertEquals(0L, manual.modelBytes)
        assertEquals(0.0, manual.rssMb, 0.0)
        assertEquals(20L, manual.updatedAt)
        assertFalse(LocalLifecycleRules.isRunning(manual))
        assertTrue(LocalLifecycleRules.isRunning(loaded))

        // A manual unload is never classified as an LMKD/Android kill.
        assertFalse(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "loaded",
                markerPresent = false,
                pidAlive = false,
                healthLoaded = false,
                userRequestedUnload = true,
            ),
        )
        assertTrue(
            LocalLifecycleRules.shouldMarkStoppedAfterKill(
                storedPhase = "loaded",
                markerPresent = false,
                pidAlive = false,
                healthLoaded = false,
                userRequestedUnload = false,
            ),
        )

        // Stale /health reporting the old Running state must not snap the UI back.
        assertEquals(
            manual,
            LocalStatusReconciler.reconcile(manual, loadedHealth, now = 30L),
        )
        // A fresh health snapshot erroring with the manual flag reconciles to user-stopped.
        val manualHealth = LocalHealthProbe.parse(
            """{"loaded":false,"phase":"stopped","user_requested_unload":true,"error":"Android killed"}""",
        )
        assertNotNull(manualHealth)
        assertTrue(manualHealth!!.userRequestedUnload)
        assertFalse(manualHealth.loaded)
        val stoppedFromHealth = LocalStatusReconciler.reconcile(loaded, manualHealth, now = 40L)
        assertEquals("stopped", stoppedFromHealth.phase)
        assertTrue(stoppedFromHealth.userRequestedUnload)
        assertFalse(stoppedFromHealth.isLoaded)
        assertNull(stoppedFromHealth.error)

        val roundtrip = EngineStatus.fromJson(JSONObject(manual.toJson().toString()))
        assertTrue(roundtrip.userRequestedUnload)
        assertEquals("stopped", roundtrip.phase)
        assertFalse(roundtrip.isLoaded)

        // The manual-unload snapshot is never overwritten by a stale loaded JSON status.
        val staleRead = EngineStatus.fromJson(
            JSONObject(loaded.toJson().toString()),
        )
        assertTrue(staleRead.isLoaded)
    }

    @Test
    fun `active model backend line is deduplicated and hides verbose diagnostics`() {
        val gpu = EngineStatus(
            phase = "loaded",
            backend = "GPU (OpenCL)",
            backendNote = "OpenCL GPU: Adreno (TM) 830",
            backendReason = BackendReason.ADRENO_OPENCL_ACTIVE,
            systemInfo = "CPU : ARMv8.2 = 1 | OpenCL : Adreno (TM) 830 = 1",
            rssMb = 2867.2,
        )
        val gpuLine = gpu.activeModelBackendLine(hasDetails = true)
        assertEquals("GPU (OpenCL) · Adreno 830 · RSS 2.80 GB", gpuLine)
        assertFalse(gpuLine.contains("Backend:"))
        assertFalse(gpuLine.contains("OpenCL active"))
        assertFalse(gpuLine.contains("n_gpu_layers"))
        assertEquals(1, Regex("GPU \\(OpenCL\\)").findAll(gpuLine).count())

        val cpu = EngineStatus(
            phase = "loaded",
            backend = "CPU (SIMD)",
            backendReason = "CPU (SIMD) fallback · OpenCL unavailable",
            rssMb = 1400.0,
        )
        assertEquals("CPU (SIMD) · tap Details", cpu.activeModelBackendLine(hasDetails = true))
        assertEquals("CPU (SIMD) · RSS 1.37 GB", cpu.activeModelBackendLine(hasDetails = false))
        val legacyCpu = EngineStatus(phase = "loaded", backend = "CPU", rssMb = 1400.0)
        assertEquals("CPU (SIMD) · tap Details", legacyCpu.activeModelBackendLine(hasDetails = true))
    }

    @Test
    fun `manual unload cancels notifications updates ACTIVE MODEL and exits without snap back`() {
        fun source(relative: String): String = listOf(
            File(relative),
            File("app/$relative"),
        ).first { it.isFile }.readText()

        val client = source("src/main/java/com/termfold/app/llm/LocalLlmClient.kt")
        assertTrue(client.contains("LocalModelStore.writeManualUnloadStopped(app)"))
        assertTrue(client.contains("Notifier.cancelAllLocalModels(app)"))
        assertTrue(client.contains("/internal/unload"))

        val service = source("src/main/java/com/termfold/app/llm/LocalLlmService.kt")
        assertTrue(service.contains("Notifier.cancelAllLocalModels(this@LocalLlmService)"))
        assertTrue(service.contains("ServiceCompat.stopForeground"))
        assertTrue(service.contains("STOP_FOREGROUND_REMOVE"))
        assertTrue(service.contains("engineManager.cancelGeneration()"))
        assertTrue(service.contains("engineManager.unload()"))
        assertTrue(service.contains("Process.killProcess"))

        val notifier = source("src/main/java/com/termfold/app/notify/Notifier.kt")
        assertTrue(notifier.contains("fun cancelAllLocalModels"))
        assertTrue(notifier.contains("cancelLocalModelStopped(context)"))
        assertTrue(notifier.contains("cancel(LOCAL_MODELS_ID)"))

        val screen = source("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt")
        assertTrue(screen.contains("status.asManualUnloadStopped()"))
        assertTrue(screen.contains("R.string.local_models_unloaded_ram_freed"))
        assertTrue(screen.contains("R.string.local_models_unloading_action"))
        assertTrue(screen.contains("activeModelBackendLine("))
        assertTrue(screen.contains("if (!ignoreStatus) status = incoming"))
        assertTrue(screen.contains("if (!optimisticUnload) wiringEnabled = snapshot.wiringEnabled"))

        val strings = source("src/main/res/values/strings.xml")
        assertTrue(strings.contains("Model unloaded · RAM freed"))
        assertTrue(strings.contains("Unloading..."))
    }

    @Test
    fun `stale loading banner clears on loaded stopped and error while manual notices stay`() {
        fun source(relative: String): String = listOf(
            File(relative),
            File("app/$relative"),
        ).first { it.isFile }.readText()

        val loading = "Loading Qwen3.5 4B GGUF + mmproj · Q4_K_M…"
        assertNull("loaded status clears the loading banner", staleLoadingNotice("loaded", true, loading, loading))
        assertNull("isLoaded clears the loading banner", staleLoadingNotice("loaded", false, loading, loading))
        assertNull("stopped clears the loading banner", staleLoadingNotice("stopped", false, loading, loading))
        assertNull("error clears the loading banner", staleLoadingNotice("error", false, loading, loading))
        assertEquals("still loading keeps the banner", loading, staleLoadingNotice("loading", false, loading, loading))

        val unloaded = "Model unloaded · RAM freed"
        assertEquals(
            "manual unload confirmation is preserved",
            unloaded,
            staleLoadingNotice("stopped", false, unloaded, loading),
        )
        assertEquals(
            "non-loading notices survive terminal statuses",
            "Downloaded model",
            staleLoadingNotice("loaded", true, "Downloaded model", loading),
        )

        val screen = source("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt")
        assertTrue(screen.contains("var loadingMessage by remember"))
        assertTrue(screen.contains("var loadingBaselineStatus by remember"))
        assertTrue(screen.contains("loadingMessage = loading"))
        assertTrue(screen.contains("loadingBaselineStatus = status"))
        assertTrue(screen.contains("snapshotFreshForLoad"))
        assertTrue(screen.contains("incoming.phase == \"error\""))
        assertTrue(screen.contains("message = staleLoadingNotice(incoming.phase, incoming.isLoaded, message, loadingMessage)"))
        assertTrue(screen.contains("loadingMessage = null"))
        assertTrue(screen.contains("R.string.local_models_load_started"))
    }
}

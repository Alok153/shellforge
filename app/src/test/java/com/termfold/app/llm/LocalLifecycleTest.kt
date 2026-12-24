package com.termfold.app.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        backend = "Adreno OpenCL",
        backendNote = "Adreno 830",
        backendReason = "Adreno OpenCL active",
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
            .put("backend", "Adreno OpenCL")
            .put("backend_note", "Adreno 830")
            .put("backend_reason", "Adreno OpenCL active")
            .put("error", JSONObject.NULL)
        val parsed = LocalHealthProbe.parse(json)
        assertNotNull(parsed)
        val health = parsed ?: error("Missing parsed health")
        assertTrue(health.loaded)
        assertEquals("loaded", health.phase)
        assertEquals("llama.cpp", health.engine)
        assertEquals("qwen3.5-4b-gguf-q4_k_m", health.modelId)
        assertEquals("Qwen3.5 4B GGUF + mmproj · Q4_K_M", health.modelName)
        assertEquals("Adreno OpenCL", health.backend)
        assertEquals("Adreno 830", health.backendNote)
        assertEquals("Adreno OpenCL active", health.backendReason)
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
        val activeReason = "Adreno OpenCL active · Adreno (TM) 830 · GGML_OPENCL_ADRENO_XMEM_GEMM=1"
        val json = JSONObject()
            .put("loaded", true)
            .put("phase", "loaded")
            .put("engine", "llama.cpp")
            .put("backend", "Adreno OpenCL")
            .put("backend_note", "OpenCL GPU: Adreno (TM) 830")
            .put("backend_reason", activeReason)
            .put("system_info", systemInfo)
        val health = LocalHealthProbe.parse(json)
        assertNotNull(health)
        assertEquals(activeReason, health!!.backendReason)
        assertEquals(systemInfo, health.systemInfo)

        val stale = EngineStatus(phase = "stopped", backend = "CPU", updatedAt = 10L)
        val reconciled = LocalStatusReconciler.reconcile(stale, health, now = 20L)
        assertEquals("Adreno OpenCL", reconciled.backend)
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
        assertEquals("Adreno OpenCL", reconciled.backend)
        assertEquals("Adreno 830", reconciled.backendNote)
        assertEquals("Adreno OpenCL active", reconciled.backendReason)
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
        assertEquals("Adreno OpenCL active", reconciled.resolvedBackendReason())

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
            BackendReason.from(EngineKind.LLAMA_CPP, "Adreno OpenCL", "Adreno 830", BackendPreference.AUTO),
        )
        val fallback = "OpenCL init failed; CPU fallback active"
        assertEquals(
            fallback,
            BackendReason.from(EngineKind.LLAMA_CPP, "CPU", fallback, BackendPreference.AUTO),
        )
        assertEquals(
            "OpenCL GPU unavailable (CPU fallback)",
            BackendReason.from(
                EngineKind.LLAMA_CPP,
                "Adreno OpenCL",
                "OpenCL GPU unavailable (CPU fallback)",
                BackendPreference.AUTO,
            ),
        )
        assertEquals(
            "CPU only selected",
            BackendReason.from(EngineKind.LLAMA_CPP, "CPU", null, BackendPreference.CPU),
        )
        assertEquals(
            "LiteRT GPU active",
            BackendReason.from(EngineKind.LITERT_LM, "LiteRT GPU", null, BackendPreference.GPU),
        )
        assertNull(BackendReason.from(EngineKind.LLAMA_CPP, "CPU", null, BackendPreference.AUTO))

        // EngineStatus serializes backendReason and falls back for older status files.
        val status = EngineStatus(
            phase = "loaded",
            backend = "Adreno OpenCL",
            backendNote = "Adreno 830",
            backendReason = "Adreno OpenCL active",
        )
        val restored = EngineStatus.fromJson(JSONObject(status.toJson().toString()))
        assertEquals("Adreno OpenCL active", restored.backendReason)
        assertEquals("Adreno OpenCL active", restored.resolvedBackendReason())

        val legacy = EngineStatus(phase = "loaded", backend = "Adreno OpenCL", backendNote = "Adreno 830")
        assertNull(legacy.backendReason)
        assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, legacy.resolvedBackendReason())

        val legacyCpu = EngineStatus(phase = "loaded", backend = "CPU", backendNote = fallback)
        assertEquals(fallback, legacyCpu.resolvedBackendReason())
    }
}

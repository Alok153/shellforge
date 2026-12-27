package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiteRtFallbackTest {

    @Test
    fun `Auto prefers GPU then retries CPU and finally text-only CPU`() {
        val attempts = LiteRtFallback.attempts(
            requested = BackendPreference.AUTO,
            effective = BackendPreference.GPU,
            supportsImages = true,
        )
        assertEquals(3, attempts.size)
        assertEquals(BackendPreference.GPU, attempts[0].backend)
        assertTrue(attempts[0].includeVision)
        assertEquals("LiteRT-LM · GPU", attempts[0].label)
        assertEquals(LiteRtFallback.GPU_NOTE, attempts[0].note)

        assertEquals(BackendPreference.CPU, attempts[1].backend)
        assertTrue("Auto retry keeps GPU-selected vision on CPU", attempts[1].includeVision)
        assertEquals("LiteRT-LM · CPU", attempts[1].label)
        assertEquals("Auto GPU unavailable — CPU fallback", attempts[1].note)

        assertEquals(BackendPreference.CPU, attempts[2].backend)
        assertFalse("final fallback disables vision", attempts[2].includeVision)
        assertEquals("LiteRT-LM · CPU", attempts[2].label)
        assertEquals("CPU (text-only fallback)", attempts[2].note)

        val textOnly = LiteRtFallback.attempts(
            requested = BackendPreference.AUTO,
            effective = BackendPreference.GPU,
            supportsImages = false,
        )
        assertEquals(listOf(BackendPreference.GPU, BackendPreference.CPU), textOnly.map { it.backend })
        assertTrue(textOnly.none { it.includeVision })
        assertEquals("Auto GPU unavailable — CPU fallback", textOnly[1].note)
    }

    @Test
    fun `explicit CPU forces CPU and disables audio vision retries text-only`() {
        val attempts = LiteRtFallback.attempts(
            requested = BackendPreference.CPU,
            effective = BackendPreference.CPU,
            supportsImages = true,
        )
        assertEquals(2, attempts.size)
        assertTrue(attempts.all { it.backend == BackendPreference.CPU })
        assertTrue(attempts.all { it.label == LiteRtFallback.CPU_LABEL })
        assertTrue(attempts[0].includeVision)
        assertNull(attempts[0].note)
        assertFalse(attempts[1].includeVision)
        assertEquals(LiteRtFallback.TEXT_ONLY_NOTE, attempts[1].note)

        val textOnly = LiteRtFallback.attempts(
            requested = BackendPreference.CPU,
            effective = BackendPreference.CPU,
            supportsImages = false,
        )
        assertEquals(1, textOnly.size)
        assertEquals(BackendPreference.CPU, textOnly[0].backend)
        assertFalse(textOnly[0].includeVision)
        assertNull(textOnly[0].note)
        assertEquals("CPU (text-only fallback)", LiteRtFallback.TEXT_ONLY_NOTE)
    }

    @Test
    fun `GPU Hybrid and NPU keep exact labels without silent CPU attempts`() {
        val gpu = LiteRtFallback.attempts(BackendPreference.GPU, BackendPreference.GPU, supportsImages = true)
        assertEquals(1, gpu.size)
        assertEquals(BackendPreference.GPU, gpu[0].backend)
        assertEquals("LiteRT-LM · GPU", gpu[0].label)
        assertTrue(gpu[0].includeVision)

        val hybrid = LiteRtFallback.attempts(BackendPreference.HYBRID, BackendPreference.GPU, supportsImages = false)
        assertEquals(1, hybrid.size)
        assertEquals(BackendPreference.GPU, hybrid[0].backend)
        assertEquals("LiteRT-LM · GPU", hybrid[0].label)

        val npu = LiteRtFallback.attempts(BackendPreference.NPU, BackendPreference.NPU, supportsImages = false)
        assertEquals(1, npu.size)
        assertEquals(BackendPreference.NPU, npu[0].backend)
        assertEquals("LiteRT-LM · NPU", npu[0].label)
    }

    @Test
    fun `runAttempts closes failed attempts physically before retrying fresh CPU config`() {
        val attempts = LiteRtFallback.attempts(
            requested = BackendPreference.AUTO,
            effective = BackendPreference.GPU,
            supportsImages = true,
        )
        val seen = ArrayList<LiteRtAttempt>()
        val closed = ArrayList<LiteRtAttempt>()
        var winner: LiteRtAttempt? = null
        val (result, chosen) = try {
            LiteRtFallback.runAttempts(attempts) { attempt ->
                seen += attempt
                try {
                    if (attempt.backend != BackendPreference.CPU) {
                        throw IllegalStateException("GPU init failed")
                    }
                    "fresh-cpu-engine"
                } catch (t: Throwable) {
                    closed += attempt
                    throw t
                }
            }.also { winner = it.second }
        } finally {
            // no-op
        }
        assertEquals("fresh-cpu-engine", result)
        assertEquals(attempts[1], chosen)
        assertEquals(attempts[1], winner)
        assertEquals(listOf(attempts[0], attempts[1]), seen)
        assertEquals(listOf(attempts[0]), closed)
        assertEquals("LiteRT-LM · CPU", chosen.label)

        // If the vision CPU config also fails, runAttempts reaches the text-only CPU attempt.
        val fallbackSeen = ArrayList<LiteRtAttempt>()
        val (textOnlyResult, textOnlyChoice) = LiteRtFallback.runAttempts(attempts) { attempt ->
            fallbackSeen += attempt
            if (attempt.includeVision) throw IllegalStateException("vision failed")
            "text-only-cpu"
        }
        assertEquals("text-only-cpu", textOnlyResult)
        assertEquals(attempts[2], textOnlyChoice)
        assertEquals(LiteRtFallback.TEXT_ONLY_NOTE, textOnlyChoice.note)
        assertFalse(textOnlyChoice.includeVision)

        val failure = runCatching {
            LiteRtFallback.runAttempts(attempts) { attempt ->
                throw IllegalStateException("failed ${attempt.backend}")
            }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message!!.contains("CPU"))
    }

    @Test
    fun `backend reason reports exact LiteRT-LM labels and fallback notes`() {
        assertEquals("LiteRT-LM · CPU", LiteRtFallback.CPU_LABEL)
        assertEquals("LiteRT-LM · GPU", LiteRtFallback.GPU_LABEL)
        assertEquals("CPU (text-only fallback)", LiteRtFallback.TEXT_ONLY_NOTE)
        assertEquals(
            "LiteRT-LM · CPU",
            BackendReason.from(EngineKind.LITERT_LM, "LiteRT-LM · CPU", null, BackendPreference.CPU),
        )
        assertEquals(
            "LiteRT-LM · GPU",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · GPU",
                "LiteRT-LM GPU accelerator active",
                BackendPreference.AUTO,
            ),
        )
        assertEquals(
            "Auto GPU unavailable — CPU fallback",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · CPU",
                "Auto GPU unavailable — CPU fallback",
                BackendPreference.AUTO,
            ),
        )
        assertEquals(
            "CPU (text-only fallback)",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · CPU",
                "CPU (text-only fallback)",
                BackendPreference.CPU,
            ),
        )
        assertEquals(
            "LiteRT-LM · NPU",
            BackendReason.from(
                EngineKind.LITERT_LM,
                "LiteRT-LM · NPU",
                "LiteRT-LM NPU / accelerator active",
                BackendPreference.NPU,
            ),
        )

        val cpuLine = EngineStatus(
            phase = "loaded",
            modelId = "gemma",
            modelName = "Gemma",
            backend = "LiteRT-LM · CPU",
        ).activeModelBackendLine(hasDetails = false)
        assertTrue(cpuLine.startsWith("LiteRT-LM · CPU"))
        val gpuLine = EngineStatus(
            phase = "loaded",
            modelId = "gemma",
            modelName = "Gemma",
            backend = "LiteRT-LM · GPU",
        ).activeModelBackendLine(hasDetails = false)
        assertTrue(gpuLine.startsWith("LiteRT-LM · GPU"))
    }

    @Test
    fun `LiteRT backend closes failed engine handle before retry and reports winning label`() {
        val source = listOf(
            File("src/main/java/com/termfold/app/llm/LiteRtLmBackend.kt"),
            File("app/src/main/java/com/termfold/app/llm/LiteRtLmBackend.kt"),
        ).first { it.isFile }.readText()
        assertTrue(source.contains("LiteRtFallback.attempts("))
        assertTrue(source.contains("LiteRtFallback.runAttempts(attempts)"))
        assertTrue(source.contains("runCatching { engine.close() }"))
        assertTrue(source.contains("backendLabel = winner.label"))
        assertTrue(source.contains("backendNote = winner.note"))
        assertTrue(source.contains("EngineConfig("))
        // Auto/GPU/Hybrid/CPU/NPU mapping must not construct a non-CPU backend for CPU attempts.
        assertTrue(source.contains("BackendPreference.GPU -> Backend.GPU()"))
        assertTrue(source.contains("BackendPreference.NPU ->"))
        assertTrue(source.contains("else -> Backend.CPU(spec.threads)"))

        val service = listOf(
            File("src/main/java/com/termfold/app/llm/LocalLlmService.kt"),
            File("app/src/main/java/com/termfold/app/llm/LocalLlmService.kt"),
        ).first { it.isFile }.readText()
        assertTrue(service.contains("LiteRtFallback.GPU_LABEL"))
        assertTrue(service.contains("LiteRtFallback.CPU_LABEL"))
        assertTrue(service.contains("LiteRtFallback.NPU_LABEL"))
        assertTrue(service.contains("stats?.backendLabel?.takeIf"))
        assertTrue(service.contains("stats?.backendNote?.takeIf"))
    }
}
